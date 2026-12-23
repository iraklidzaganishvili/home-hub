package com.ikohub.claude

import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** In-memory pc-agent: records calls, answers like the real routes (state changes and error codes included). */
private class FakeCBox : CBoxService {
    val calls = mutableListOf<String>()
    var sessions = mutableMapOf("s1" to CBoxSession("s1", title = "one", created = 1.0, state = CBoxState.Idle))
    /** Messages per session (snapshot = the last `limit` of them; older pages via `before`). */
    val history = mutableMapOf("s1" to listOf(CBoxMessage("m1", 1, CBoxMessage.Role.User, "hello")))
    var fail: String? = null
    /** Fails the next matching call with an HTTP error code body. */
    var httpFail: Pair<String, CBoxHttpException>? = null
    var viewer: Boolean? = null
    /** The registry can't be read: the list answers 503 registry_blocked. */
    var blocked = false
    var hasMoreOverride: Boolean? = null
    /** When set, `session()` waits on it (an in-flight snapshot). */
    var gate: CompletableDeferred<Unit>? = null
    /** One channel per stream connection; null item = the PC closes the stream. */
    val stream = Channel<CBoxStreamItem?>(Channel.UNLIMITED)
    var closeReply: (String) -> CBoxSession? = { id -> change(id) { it.copy(state = CBoxState.Closing) } }

    private fun check(call: String) {
        calls += call
        fail?.let { throw IOException(it) }
        httpFail?.let { (prefix, e) -> if (call.startsWith(prefix)) { httpFail = null; throw e } }
    }
    fun change(id: String, f: (CBoxSession) -> CBoxSession) = f(sessions.getValue(id)).also { sessions[id] = it }

    override suspend fun sessions(archived: Boolean) = check("sessions$archived").let {
        if (blocked) throw CBoxHttpException(503, "registry_blocked", cboxError(503, """{"error":"registry_blocked"}""")!!)
        CBoxSessionList(sessions.values.filter { archived || !it.isArchived }, listOf("C:\\Users\\User"), 2, 10.0)
    }
    override suspend fun session(id: String, before: Int?, limit: Int?): CBoxSnapshot {
        check("session $id before=$before limit=$limit")
        val all = history[id].orEmpty().filter { before == null || it.seq < before }
        val page = all.takeLast(limit ?: 200)
        gate?.let { g -> gate = null; g.await() }
        return CBoxSnapshot(sessions.getValue(id), page, cursor = "7", now = 10.0,
            hasMore = hasMoreOverride ?: (page.size < all.size), viewerAvailable = viewer)
    }
    /** What send / create answer as `message` (null = an agent that doesn't return it). */
    var replyDelivery: CBoxMessage.Delivery? = CBoxMessage.Delivery.Pending
    var replyError: String? = null
    private var seq = 100
    private fun pcCopy(text: String?, clientId: String?) = if (text == null || clientId == null || replyDelivery == null) null
        else CBoxMessage("client-$clientId", ++seq, CBoxMessage.Role.User, text, clientId = clientId, delivery = replyDelivery, error = replyError)
    override suspend fun create(cwd: String, model: String?, effort: String?, text: String?, clientId: String?): CBoxReply {
        createClientId = clientId // recorded even when the call fails (the PC may still have made it)
        check("create $cwd $model $effort $text ${clientId != null}")
        createGate?.let { g -> createGate = null; g.await() }
        val s = CBoxSession("s2", cwd = cwd, created = 2.0, state = CBoxState.Starting).also { sessions["s2"] = it }
        return CBoxReply(s, pcCopy(text, clientId))
    }
    var createGate: CompletableDeferred<Unit>? = null
    var createClientId: String? = null
    /** When set, `send()` / `close()` wait on it (an in-flight action). */
    var actionGate: CompletableDeferred<Unit>? = null
    /** null = the default end (archive); else `end()` records `end <id>` and returns this session state. */
    var endState: CBoxState? = null
    override suspend fun end(id: String): CBoxSession {
        val st = endState ?: return super.end(id)
        check("end $id")
        return change(id) { it.copy(state = st) }
    }
    /** When set, `patch()` waits on it (an archive still killing Claude on the PC). */
    var patchGate: CompletableDeferred<Unit>? = null
    override suspend fun patch(id: String, title: String?, archived: Boolean?) = check("patch $id $title $archived").let {
        patchGate?.let { g -> patchGate = null; g.await() }
        change(id) { s -> s.copy(title = title ?: s.title, state = if (archived == true) CBoxState.Archived else if (archived == false) CBoxState.Stopped else s.state) }
    }
    val sent = mutableListOf<Pair<String, String?>>()
    /** The `attachment_ids` of each send, in order. */
    val sentIds = mutableListOf<List<String>>()
    override suspend fun send(id: String, text: String, clientId: String?, attachmentIds: List<String>): CBoxReply {
        sentIds += attachmentIds // recorded even when the call fails (the request carried them)
        check("send $id $text")
        sent += text to clientId
        val s = change(id) { it.copy(state = CBoxState.Working) }
        val m = pcCopy(text, clientId)
        actionGate?.let { g -> actionGate = null; g.await() }
        return CBoxReply(s, m)
    }
    /** When set, `interrupt()` waits on it (the Escape still on its way). */
    var interruptGate: CompletableDeferred<Unit>? = null
    override suspend fun interrupt(id: String) = check("interrupt $id").let {
        interruptGate?.let { g -> interruptGate = null; g.await() }
        change(id) { it }
    }
    override suspend fun keys(id: String, keys: List<String>) = check("keys $id $keys").let { change(id) { it.copy(prompt = null) } }
    override suspend fun screenKeys(id: String, keys: List<String>, cardRev: Long?): CBoxSession {
        calls += "cardRev $id $cardRev"
        return keys(id, keys)
    }
    override suspend fun choose(id: String, revision: Long, optionId: String) =
        check("choose $id $revision $optionId").let { change(id) { it.copy(prompt = null, state = CBoxState.Working) } }
    override suspend fun show(id: String) = check("show $id").let { change(id) { it.copy(window = true) } }
    override suspend fun close(id: String): CBoxSession? {
        check("close $id")
        val r = closeReply(id)
        actionGate?.let { g -> actionGate = null; g.await() }
        return r
    }
    override suspend fun resume(id: String) = check("resume $id").let { change(id) { it.copy(state = CBoxState.Starting) } }
    override suspend fun viewerAvailable(): Boolean? = check("health").let { viewer }
    override fun events(after: String?): Flow<CBoxStreamItem> = flow {
        calls += "events $after"
        while (true) emit(stream.receive() ?: break)
    }
}

class ClaudeBoxModelTest {
    private fun model(fake: FakeCBox, block: suspend CoroutineScope.(ClaudeBoxModel) -> Unit) = runBlocking {
        val m = ClaudeBoxModel(fake, this) { 0.0 }
        block(m)
        m.stop()
    }

    private suspend fun settle() = repeat(50) { yield() }
    private fun msg(id: String, seq: Int, text: String = id, role: CBoxMessage.Role = CBoxMessage.Role.Assistant) =
        CBoxMessage(id, seq, role, text, created = seq.toDouble())
    private fun FakeCBox.two() {
        sessions["s2"] = CBoxSession("s2", title = "two", created = 2.0, state = CBoxState.Working)
        history["s2"] = listOf(msg("b1", 1, "two-a"))
    }
    private fun waiting(revision: Long? = 4) = CBoxPrompt(CBoxPrompt.Kind.Permission, "Run ls?",
        options = listOf(CBoxOption("1", "Yes", id = "yes"), CBoxOption("Down", "No", id = "no", keys = listOf("Down", "Enter"))),
        revision = revision)

    @Test
    fun refreshLoadsSessionsAndTheOpenTabButNeverTheCursor() = model(FakeCBox()) { m ->
        m.refresh()
        val ui = m.ui.value
        assertTrue(ui.loaded)
        assertEquals(listOf("c:s1"), ui.tabs.map { it.key })
        assertEquals(listOf("hello"), ui.store.messages("s1").map { it.text })
        assertTrue(ui.store.isLoaded("s1"))
        assertNull("a snapshot's cursor must not move the stream's", ui.store.cursor)
        assertEquals(10.0, ui.store.skew, 0.0)
    }

    @Test
    fun streamOwnsTheCursorAndReconnectsFromIt() {
        val fake = FakeCBox()
        model(fake) { m ->
            m.start()
            fake.stream.send(CBoxStreamItem.connected)
            settle()
            assertEquals(Link.Live, m.ui.value.link)
            assertTrue(m.ui.value.store.isLoaded("s1"))
            assertNull(m.ui.value.store.cursor)
            fake.stream.send(CBoxStreamItem("b-8", CBoxEvent.Status("s1", CBoxState.Waiting, null, waiting())))
            settle()
            assertEquals("b-8", m.ui.value.store.cursor)
            assertEquals(CBoxState.Waiting, m.ui.value.store.sessions["s1"]!!.state)
            val snapshots = fake.calls.count { it.startsWith("session s1") }
            fake.stream.send(null) // the PC drops the stream
            settle()
            // backoff is 1 s; wait it out without a real clock dependency
            kotlinx.coroutines.delay(1_200)
            fake.stream.send(CBoxStreamItem.connected)
            settle()
            assertTrue("reconnect resumes from the stream's own cursor", "events b-8" in fake.calls)
            assertEquals("a valid cursor keeps loaded tabs", snapshots, fake.calls.count { it.startsWith("session s1") })
        }
    }

    @Test
    fun resetInvalidatesEveryTabNotJustTheOpenOne() {
        val fake = FakeCBox().apply { two() }
        model(fake) { m ->
            m.start()
            fake.stream.send(CBoxStreamItem.connected)
            settle()
            m.select("c:s2")
            settle()
            assertTrue(m.ui.value.store.isLoaded("s1"))
            assertTrue(m.ui.value.store.isLoaded("s2"))
            // While away, s1 got a reply the stream can't replay.
            fake.history["s1"] = fake.history.getValue("s1") + msg("m2", 2, "missed reply")
            fake.stream.send(CBoxStreamItem("b-20", CBoxEvent.Reset))
            settle()
            assertEquals("b-20", m.ui.value.store.cursor)
            assertTrue("the open tab refetches", m.ui.value.store.isLoaded("s2"))
            assertFalse("background tabs are stale until shown", m.ui.value.store.isLoaded("s1"))
            m.select("c:s1")
            settle()
            assertEquals(listOf("hello", "missed reply"), m.ui.value.store.messages("s1").map { it.text })
        }
    }

    @Test
    fun oneStreamedMessageDoesNotMarkAnUnopenedTabLoaded() {
        val fake = FakeCBox().apply { two() }
        model(fake) { m ->
            m.start()
            fake.stream.send(CBoxStreamItem.connected)
            settle()
            fake.history["s2"] = fake.history.getValue("s2") + msg("b2", 2, "two-b") // the PC has it too
            fake.stream.send(CBoxStreamItem("b-9", CBoxEvent.Message("s2", msg("b2", 2, "two-b"))))
            settle()
            assertFalse(m.ui.value.store.isLoaded("s2"))
            m.select("c:s2")
            settle()
            assertTrue("session s2 before=null limit=${ClaudeBoxModel.PAGE}" in fake.calls)
            assertEquals(listOf("two-a", "two-b"), m.ui.value.store.messages("s2").map { it.text })
        }
    }

    @Test
    fun eventsDuringAnInFlightSnapshotAreMergedNotOverwritten() {
        val fake = FakeCBox()
        model(fake) { m ->
            m.start()
            fake.gate = CompletableDeferred()
            val gate = fake.gate!!
            fake.stream.send(CBoxStreamItem.connected)
            settle()
            assertTrue(m.ui.value.store.isFetching("s1"))
            // While the snapshot is on its way: a new reply streams in and the session starts working.
            fake.stream.send(CBoxStreamItem("b-3", CBoxEvent.Message("s1", msg("m2", 2, "streamed"))))
            fake.stream.send(CBoxStreamItem("b-4", CBoxEvent.Status("s1", CBoxState.Working, "✻ thinking", null)))
            settle()
            gate.complete(Unit) // the snapshot was taken before m2 and still says idle
            settle()
            val st = m.ui.value.store
            assertEquals(listOf("hello", "streamed"), st.messages("s1").map { it.text })
            assertEquals(CBoxState.Working, st.sessions["s1"]!!.state)
            assertTrue(st.isLoaded("s1"))
            assertFalse(st.isFetching("s1"))
        }
    }

    @Test
    fun sendCarriesAClientIdAndThePcCopyReplacesTheEcho() {
        val fake = FakeCBox()
        model(fake) { m ->
            m.refresh()
            m.setDraft("s1", "  fix it  ")
            val job = m.send("s1", "  fix it  ")!!
            val echo = m.ui.value.store.messages("s1").last()
            assertEquals("fix it", echo.text)
            assertTrue(echo.isLocal)
            assertEquals(UserTurnState.Sending, userTurnState(echo))
            assertEquals("", m.ui.value.draft("s1"))
            job.join()
            assertEquals(CBoxState.Working, m.ui.value.store.sessions["s1"]!!.state)
            val clientId = fake.sent.single().second
            assertEquals(echo.clientId, clientId)
            assertTrue(m.ui.value.busy.isEmpty())
            assertNull(m.send("s1", "   "))
            assertNull(m.send("s1", "x".repeat(64 * 1024 + 1)))
            assertEquals("Message too long (64 KiB max).", m.ui.value.error)
        }
    }

    /** 1.8.2 (slice D's find): a second send while the first POST is in flight used to be dropped silently. */
    @Test
    fun twoQuickSendsBothGoOutInOrderOneAtATime() {
        val fake = FakeCBox()
        model(fake) { m ->
            m.refresh()
            fake.actionGate = CompletableDeferred()
            val gate = fake.actionGate!!
            val first = m.send("s1", "first")!!
            assertTrue("the key spins", m.ui.value.isSending("s1"))
            assertNull("Send is never refused for a send in flight", m.ui.value.sendBlock(m.ui.value.store.sessions["s1"]!!))
            val second = m.send("s1", "second")
            assertTrue("accepted, not dropped", second != null)
            settle()
            assertEquals("the second waits for the first reply", listOf("first"), fake.sent.map { it.first })
            val echoes = m.ui.value.store.messages("s1").filter { it.isLocal }.map { it.text to userTurnState(it) }
            assertEquals(listOf("first" to UserTurnState.Sending, "second" to UserTurnState.Sending), echoes)
            val third = m.send("s1", "third")!!
            gate.complete(Unit)
            first.join(); second!!.join(); third.join()
            assertEquals(listOf("first", "second", "third"), fake.sent.map { it.first })
            assertEquals("one client_id each, no duplicates", 3, fake.sent.map { it.second }.toSet().size)
            assertFalse(m.ui.value.isSending("s1"))
            assertNull(m.ui.value.error)
        }
    }

    /**
     * 1.9.2 (the user: a new chat is "way too slow"): the user can type into a chat that is still starting. The message shows at
     * once (Sending…) and goes to the PC when the session left `starting` (a 1.9.1 agent may refuse a send while its
     * trust dialog is up), in order.
     */
    @Test
    fun aMessageTypedWhileStartingGoesOutOnceClaudeIsReady() {
        val fake = FakeCBox()
        fake.sessions["s1"] = CBoxSession("s1", title = "one", created = 1.0, state = CBoxState.Starting)
        model(fake) { m ->
            m.start()
            fake.stream.send(CBoxStreamItem.connected)
            settle()
            val starting = m.ui.value.store.sessions.getValue("s1")
            assertNull("nothing blocks Send while starting", m.ui.value.sendBlock(starting))
            assertNull("the composer's starting line is a hint", composerGate(starting, composerReason(starting, null), null))
            assertEquals("Claude is starting…", composerReason(starting, null))
            val a = m.send("s1", "first")
            val b = m.send("s1", "second")
            assertNotNull(a); assertNotNull(b)
            settle()
            assertEquals(listOf("first", "second"), m.ui.value.store.messages("s1").filter { it.isLocal }.map { it.text })
            assertTrue("held until Claude is ready", fake.sent.isEmpty())
            assertTrue(m.ui.value.isSending("s1"))
            fake.change("s1") { it.copy(state = CBoxState.Idle) }
            fake.stream.send(CBoxStreamItem("e1", CBoxEvent.Session(fake.sessions.getValue("s1"))))
            a!!.join(); b!!.join()
            assertEquals(listOf("first", "second"), fake.sent.map { it.first })
        }
    }

    /** 1.9.3 (the user: new chat too slow): a create the PC accepted reconnects a stream waiting out its backoff at once. */
    @Test
    fun aCreateWakesTheStreamOutOfItsBackoff() {
        val fake = FakeCBox()
        model(fake) { m ->
            m.start()
            fake.stream.send(CBoxStreamItem.connected)
            settle()
            assertEquals(Link.Live, m.ui.value.link)
            fake.stream.send(null) // the PC drops the stream: the next try is 1 s away
            withTimeout(1_000) { while (m.ui.value.link == Link.Live) delay(5) }
            val tries = fake.calls.count { it.startsWith("events") }
            m.create("C:\\Users\\User", null, null, null).join()
            withTimeout(500) { while (fake.calls.count { it.startsWith("events") } == tries) delay(5) }
        }
    }

    /** 1.9.3: a starting chat says "Claude is starting…" at once; any other unloaded chat spins until its snapshot. */
    @Test
    fun aStartingChatShowsItsTextNotASpinner() {
        assertFalse(chatEmptySpinner(CBoxSession("s2", state = CBoxState.Starting), loaded = false))
        assertTrue(chatEmptySpinner(CBoxSession("s2", state = CBoxState.Idle), loaded = false))
        assertFalse(chatEmptySpinner(CBoxSession("s2", state = CBoxState.Idle), loaded = true))
    }

    /** fix1 (lapp × slow seam): two fakes behind the real router, laptop picked for new chats. */
    private fun laptopModel(block: suspend CoroutineScope.(ClaudeBoxModel, FakeCBox, FakeCBox) -> Unit) = runBlocking {
        val pc = FakeCBox()
        val lap = FakeCBox().apply { sessions.clear(); history.clear() }
        val router = CBoxRouter(mapOf(CBoxMachine.Pc to pc, CBoxMachine.Laptop to lap), CBoxMachinePrefs.Memory(),
            laptopTimeoutMs = 1_000L, laptopRetryMs = 50L)
        router.pick(CBoxMachine.Laptop)
        val m = ClaudeBoxModel(router, this) { 0.0 }
        block(m, pc, lap)
        m.stop()
    }

    /** fix1: slow's "type while starting" also holds a laptop chat's first message, then sends it to laptop only. */
    @Test
    fun aLaptopChatTypedWhileStartingGoesToTheLaptopOnceReady() = laptopModel { m, pc, lap ->
        m.start()
        pc.stream.send(CBoxStreamItem.connected)
        lap.stream.send(CBoxStreamItem.connected)
        settle()
        m.create("~", null, null, null)?.join()
        settle()
        assertEquals(CBoxMachine.Laptop, m.machines!!.machineOf("s2"))
        assertTrue(lap.calls.any { it.startsWith("create ") })
        assertTrue(pc.calls.none { it.startsWith("create ") })
        assertEquals(CBoxState.Starting, m.ui.value.store.sessions.getValue("s2").state)
        val a = m.send("s2", "first")
        assertNotNull(a)
        settle()
        assertTrue("held until Claude is ready", lap.sent.isEmpty())
        lap.change("s2") { it.copy(state = CBoxState.Idle) }
        lap.stream.send(CBoxStreamItem("e1", CBoxEvent.Session(lap.sessions.getValue("s2"))))
        withTimeout(5_000) { a!!.join() }
        assertEquals(listOf("first"), lap.sent.map { it.first })
        assertTrue("never sent to the PC", pc.sent.isEmpty())
    }

    /** fix1: "Show on PC" on a laptop chat does nothing (the laptop agent has no PC window), even with the PC's viewer up. */
    @Test
    fun showOnPcNeverGoesOutForALaptopChat() = laptopModel { m, pc, lap ->
        pc.viewer = true
        m.start()
        pc.stream.send(CBoxStreamItem.connected)
        lap.stream.send(CBoxStreamItem.connected)
        settle()
        m.create("~", null, null, null)?.join()
        settle()
        lap.change("s2") { it.copy(state = CBoxState.Idle) }
        lap.stream.send(CBoxStreamItem("e1", CBoxEvent.Session(lap.sessions.getValue("s2"))))
        settle()
        assertNull(m.showOnPc("s2"))
        settle()
        assertTrue(lap.calls.none { it.startsWith("show") } && pc.calls.none { it.startsWith("show") })
    }

    /** 1.9.2: a start that fails (stopped) never sends what waited for it: it stays a failed bubble with Retry. */
    @Test
    fun aMessageWaitingForAFailedStartIsHeldBack() {
        val fake = FakeCBox()
        fake.sessions["s1"] = CBoxSession("s1", title = "one", created = 1.0, state = CBoxState.Starting)
        model(fake) { m ->
            m.start()
            fake.stream.send(CBoxStreamItem.connected)
            settle()
            val a = m.send("s1", "first")!!
            settle()
            fake.stream.send(CBoxStreamItem("e1", CBoxEvent.Session(fake.change("s1") { it.copy(state = CBoxState.Stopped) })))
            a.join()
            assertTrue(fake.sent.isEmpty())
            assertEquals(STOPPED_BEFORE_SEND, m.ui.value.store.messages("s1").single { it.isFailed }.error)
        }
    }

    /** 1.8.3 (review P3): a send queued behind a slow one must not go out after Stop session (it would resume Claude). */
    @Test
    fun aSendQueuedBeforeStopSessionIsHeldBackWithRetry() {
        val fake = FakeCBox()
        model(fake) { m ->
            m.refresh()
            fake.actionGate = CompletableDeferred()
            val gate = fake.actionGate!!
            val a = m.send("s1", "slow one")!!
            val b = m.send("s1", "queued one")!!
            settle()
            val stop = m.close("s1")
            gate.complete(Unit)
            a.join(); b.join(); stop.join()
            assertEquals("only the send before Stop went out", listOf("slow one"), fake.sent.map { it.first })
            assertTrue(fake.calls.contains("close s1"))
            val held = m.ui.value.store.messages("s1").single { it.isFailed }
            assertEquals("queued one", held.text)
            assertEquals(STOPPED_BEFORE_SEND, held.error)
            assertEquals(UserTurnState.Failed, userTurnState(held))
            assertFalse(m.ui.value.isSending("s1"))
            // An explicit Retry sends it (the PC resumes a stopped session for it).
            fake.change("s1") { it.copy(state = CBoxState.Stopped) }
            m.retry("s1", held)
            settle()
            assertEquals(listOf("slow one", "queued one"), fake.sent.map { it.first })
            assertEquals(held.clientId, fake.sent.last().second)
        }
    }

    @Test
    fun aSendQueuedBeforeEndSessionIsHeldBack() {
        val fake = FakeCBox()
        fake.endState = CBoxState.Stopped
        model(fake) { m ->
            m.refresh()
            fake.actionGate = CompletableDeferred()
            val gate = fake.actionGate!!
            val a = m.send("s1", "slow one")!!
            val b = m.send("s1", "queued one")!!
            settle()
            val end = m.endSession("s1")
            gate.complete(Unit)
            a.join(); b.join(); end.join()
            assertEquals(listOf("slow one"), fake.sent.map { it.first })
            assertEquals("queued one", m.ui.value.store.messages("s1").single { it.isFailed }.text)
        }
    }

    /** A send to a session that is already stopped still resumes it (unchanged): only a stop after queueing drops. */
    @Test
    fun aSendToAnAlreadyStoppedSessionStillGoesOut() {
        val fake = FakeCBox()
        fake.sessions["s1"] = fake.sessions.getValue("s1").copy(state = CBoxState.Stopped)
        model(fake) { m ->
            m.refresh()
            m.send("s1", "wake up")!!.join()
            assertEquals(listOf("wake up"), fake.sent.map { it.first })
        }
    }

    @Test
    fun aFailedQueuedSendKeepsItsTextAndTheNextStillGoesOut() {
        val fake = FakeCBox()
        model(fake) { m ->
            m.refresh()
            fake.actionGate = CompletableDeferred()
            val gate = fake.actionGate!!
            val a = m.send("s1", "warm up")!!
            fake.httpFail = "send s1 lost one" to CBoxHttpException(503, "write_failed", "Couldn't type it on the PC")
            val b = m.send("s1", "lost one")!!
            val c = m.send("s1", "after it")!!
            gate.complete(Unit)
            a.join(); b.join(); c.join()
            assertEquals(listOf("warm up", "after it"), fake.sent.map { it.first })
            val failed = m.ui.value.store.messages("s1").single { it.isFailed }
            assertEquals("lost one", failed.text)
            assertEquals(UserTurnState.Failed, userTurnState(failed))
            m.retry("s1", failed)
            settle()
            assertEquals(listOf("warm up", "after it", "lost one"), fake.sent.map { it.first })
            assertEquals(failed.clientId, fake.sent.last().second)
            assertEquals(3, fake.sent.map { it.second }.toSet().size)
        }
    }

    @Test
    fun aFailedSendIsMarkedFailedAndRetriesUnderTheSameClientId() {
        val fake = FakeCBox()
        model(fake) { m ->
            m.refresh()
            fake.fail = "Can't reach the PC."
            m.send("s1", "do it")!!.join()
            val failed = m.ui.value.store.messages("s1").last()
            assertEquals(UserTurnState.Failed, userTurnState(failed))
            assertEquals("Can't reach the PC.", failed.error)
            assertNull("the bubble carries the error, not the error line", m.ui.value.error)
            fake.fail = null
            m.retry("s1", failed)
            settle()
            assertEquals(failed.clientId, fake.sent.single().second)
            assertEquals("do it", fake.sent.single().first)
            assertEquals(UserTurnState.Sending, userTurnState(m.ui.value.store.messages("s1").last()))
            assertTrue(m.ui.value.retrying.isEmpty())
        }
    }

    @Test
    fun attachmentsGoOutAsAttachmentIdsAndARetrySendsThemAgain() {
        val fake = FakeCBox()
        model(fake) { m ->
            m.refresh()
            val files = listOf(CBoxFile("shot (1).png", "shot.png"), CBoxFile("notes.pdf", "notes.pdf"))
            fake.fail = "offline"
            m.send("s1", "  look  ", files)!!.join()
            val failed = m.ui.value.store.messages("s1").last()
            assertEquals("look", failed.text)
            assertEquals(files, failed.attachments)
            assertEquals(listOf("shot (1).png", "notes.pdf"), fake.sentIds.single())
            fake.fail = null
            m.retry("s1", failed)
            settle()
            assertEquals(listOf("shot (1).png", "notes.pdf"), fake.sentIds.last())
            assertEquals(2, fake.sentIds.size)
            assertEquals(failed.clientId, fake.sent.single().second)
        }
    }

    @Test
    fun aFileAloneIsAMessageButNothingAtAllIsNot() {
        val fake = FakeCBox()
        model(fake) { m ->
            m.refresh()
            m.send("s1", "", listOf(CBoxFile("a.png", "a.png")))!!.join()
            assertEquals("" to fake.sent.single().second, fake.sent.single())
            assertEquals(listOf("a.png"), fake.sentIds.single())
            assertNull(m.send("s1", "  ", emptyList()))
            assertEquals(1, fake.sent.size)
        }
    }

    @Test
    fun aTextSendHasNoAttachmentIds() {
        val fake = FakeCBox()
        model(fake) { m ->
            m.refresh()
            m.send("s1", "hi")!!.join()
            assertEquals(emptyList<String>(), fake.sentIds.single())
        }
    }

    @Test
    fun editGivesBackAFailedMessagesFilesAndAFilesOnlyOneKeepsTheDraft() {
        val fake = FakeCBox()
        model(fake) { m ->
            m.refresh()
            fake.fail = "offline"
            val files = listOf(CBoxFile("a.png", "a.png"))
            m.send("s1", "", files)!!.join()
            val failed = m.ui.value.store.messages("s1").last()
            m.setDraft("s1", "typed meanwhile")
            assertEquals(files, m.edit("s1", failed))
            assertEquals("typed meanwhile", m.ui.value.draft("s1"))
            assertTrue(m.ui.value.store.messages("s1").none { it.isLocal })
            assertNull("only failed local messages", m.edit("s1", failed.copy(delivery = CBoxMessage.Delivery.Pending)))
        }
    }

    @Test
    fun stopIsIgnoredWhileOneIsInFlight() {
        val fake = FakeCBox()
        model(fake) { m ->
            m.refresh()
            fake.interruptGate = CompletableDeferred()
            val gate = fake.interruptGate!!
            val first = m.interrupt("s1")
            assertNotNull(first)
            assertTrue(m.ui.value.stopping("s1"))
            assertNull("a double tap sends no second Escape", m.interrupt("s1"))
            settle()
            gate.complete(Unit)
            first!!.join()
            assertFalse(m.ui.value.stopping("s1"))
            assertEquals(1, fake.calls.count { it == "interrupt s1" })
            m.interrupt("s1")!!.join()
            assertEquals(2, fake.calls.count { it == "interrupt s1" })
        }
    }

    @Test
    fun editTakesAFailedMessageBackIntoTheComposer() {
        val fake = FakeCBox()
        model(fake) { m ->
            m.refresh()
            fake.fail = "offline"
            m.send("s1", "draft me")!!.join()
            val failed = m.ui.value.store.messages("s1").last()
            val epoch = m.ui.value.draftEpoch
            m.edit("s1", failed)
            assertEquals("draft me", m.ui.value.draft("s1"))
            assertEquals(epoch + 1, m.ui.value.draftEpoch)
            assertTrue(m.ui.value.store.messages("s1").none { it.isLocal })
        }
    }

    @Test
    fun sendIsRefusedWhileAPromptIsOpenAndA409PromptOpenFailsTheBubble() {
        val fake = FakeCBox()
        model(fake) { m ->
            fake.change("s1") { it.copy(state = CBoxState.Waiting, prompt = waiting()) }
            m.refresh()
            val s = m.ui.value.store.sessions["s1"]!!
            assertEquals("Answer Claude's question first", m.ui.value.sendBlock(s))
            m.setDraft("s1", "yes please")
            assertNull(m.send("s1", "yes please"))
            assertEquals("yes please", m.ui.value.draft("s1"))
            assertTrue(fake.calls.none { it.startsWith("send") })
            assertEquals("Answer Claude's question first.", m.ui.value.error)
            // The PC saw a prompt the phone didn't yet: 409 prompt_open.
            fake.change("s1") { it.copy(state = CBoxState.Idle, prompt = null) }
            m.refresh()
            fake.httpFail = "send" to CBoxHttpException(409, "prompt_open", cboxError(409, """{"error":"prompt_open"}""")!!)
            m.send("s1", "now")!!.join()
            assertEquals("Answer Claude's question first.", m.ui.value.store.messages("s1").last().error)
        }
    }

    @Test
    fun promptChoiceSendsRevisionAndOptionId() {
        val fake = FakeCBox()
        model(fake) { m ->
            fake.change("s1") { it.copy(state = CBoxState.Waiting, prompt = waiting()) }
            m.refresh()
            m.choose("s1", waiting(), waiting().options[1])
            settle()
            assertTrue("choose s1 4 no" in fake.calls)
            assertNull(m.ui.value.store.sessions["s1"]!!.prompt)
        }
    }

    @Test
    fun aStalePromptRefetchesTheCard() {
        val fake = FakeCBox()
        model(fake) { m ->
            fake.change("s1") { it.copy(state = CBoxState.Waiting, prompt = waiting(4)) }
            m.refresh()
            val newer = waiting(5).copy(title = "Run rm?")
            fake.change("s1") { it.copy(prompt = newer) }
            fake.httpFail = "choose" to CBoxHttpException(409, "stale_prompt", cboxError(409, """{"error":"stale_prompt"}""")!!)
            m.choose("s1", waiting(4), waiting().options[0])
            settle()
            assertEquals(newer, m.ui.value.store.sessions["s1"]!!.prompt)
            // reference app: no error line; the reloaded revision is noted for the card, and a new pick clears the note.
            assertEquals(null, m.ui.value.error)
            assertEquals(mapOf("s1" to 5L), m.ui.value.promptNotes)
            assertEquals(false, chooseKey("s1") in m.ui.value.busy)
            m.choose("s1", newer, newer.options[0])
            settle()
            assertEquals(emptyMap<String, Long>(), m.ui.value.promptNotes)
        }
    }

    /** 1.9.0: a terminal-only refusal is a line on that session's card and a reload, never a raw-screen open. */
    @Test
    fun aTerminalOnlyRefusalIsACardLineAndAReloadNeverARawOpen() {
        val fake = FakeCBox()
        model(fake) { m ->
            fake.change("s1") { it.copy(state = CBoxState.Waiting, prompt = waiting(4)) }
            m.refresh()
            for (code in listOf("prompt_clipped", "screen_unclear")) {
                val snaps = fake.calls.count { it.startsWith("session s1") }
                fake.httpFail = "choose" to CBoxHttpException(409, code, cboxError(409, """{"error":"$code"}""")!!)
                m.choose("s1", waiting(4), waiting().options[0])
                settle()
                assertEquals(code, screenCardError(code), m.ui.value.cardErrors["s1"])
                assertEquals("no global error line: it's on the card", null, m.ui.value.error)
                assertEquals("the card reloads", snaps + 1, fake.calls.count { it.startsWith("session s1") })
                assertEquals(false, chooseKey("s1") in m.ui.value.busy)
            }
            // A pick that goes through clears the line.
            m.choose("s1", waiting(4), waiting().options[0])
            settle()
            assertEquals(null, m.ui.value.cardErrors["s1"])
        }
    }

    @Test
    fun screenKeysGoThroughTheKeysRouteAndARefusalStaysOnTheCard() {
        val fake = FakeCBox()
        model(fake) { m ->
            fake.change("s1") { it.copy(state = CBoxState.Waiting, prompt = CBoxPrompt(lines = listOf("? huh"), revision = 7)) }
            m.refresh()
            m.screenKey("s1", "Enter", 7)
            settle()
            assertTrue(fake.calls.toString(), "keys s1 [Enter]" in fake.calls)
            assertTrue("the tapped card's revision goes with the key: ${fake.calls}", "cardRev s1 7" in fake.calls)
            m.screenKey("s1", "rm -rf") // not on the allowlist: never sent
            settle()
            assertTrue(fake.calls.none { it.startsWith("keys s1 [rm") })
            fake.change("s1") { it.copy(state = CBoxState.Waiting, prompt = CBoxPrompt(lines = listOf("? huh"))) }
            val snaps = fake.calls.count { it.startsWith("session s1") }
            fake.httpFail = "keys" to CBoxHttpException(409, "screen_unclear", cboxError(409, """{"error":"screen_unclear"}""")!!)
            m.screenKey("s1", "3")
            settle()
            assertEquals(screenCardError("screen_unclear"), m.ui.value.cardErrors["s1"])
            assertEquals(null, m.ui.value.error)
            assertEquals(snaps + 1, fake.calls.count { it.startsWith("session s1") })
            m.dismissCardError("s1")
            assertEquals(null, m.ui.value.cardErrors["s1"])
        }
    }

    /** Review P3: the card's error line goes when its wait ends, so it never shows on the next, unrelated card. */
    @Test
    fun aCardErrorIsClearedWhenTheWaitEnds() {
        val fake = FakeCBox()
        model(fake) { m ->
            fake.change("s1") { it.copy(state = CBoxState.Waiting, prompt = CBoxPrompt(lines = listOf("? huh"))) }
            m.refresh()
            fake.httpFail = "keys" to CBoxHttpException(409, "screen_unclear", cboxError(409, """{"error":"screen_unclear"}""")!!)
            m.screenKey("s1", "3")
            settle()
            assertEquals(screenCardError("screen_unclear"), m.ui.value.cardErrors["s1"])
            fake.change("s1") { it.copy(state = CBoxState.Idle, prompt = null) }
            m.refresh()
            settle()
            assertEquals(null, m.ui.value.cardErrors["s1"])
        }
    }

    @Test
    fun refreshScreenReloadsQuietly() {
        val fake = FakeCBox()
        model(fake) { m ->
            m.refresh()
            val snaps = fake.calls.count { it.startsWith("session s1") }
            fake.change("s1") { it.copy(state = CBoxState.Waiting, prompt = CBoxPrompt(lines = listOf("new screen"))) }
            m.refreshScreen("s1")
            settle()
            assertEquals(snaps + 1, fake.calls.count { it.startsWith("session s1") })
            assertEquals(listOf("new screen"), m.ui.value.store.sessions["s1"]?.prompt?.lines)
            fake.fail = "offline"
            m.refreshScreen("s1")
            settle()
            assertEquals("an auto refresh that fails is silent", null, m.ui.value.error)
        }
    }

    @Test
    fun anAgentWithoutRevisionsGetsTheFullKeySequence() {
        val fake = FakeCBox()
        model(fake) { m ->
            fake.change("s1") { it.copy(state = CBoxState.Waiting, prompt = waiting(null)) }
            m.refresh()
            m.choose("s1", waiting(null), waiting(null).options[1])
            settle()
            assertTrue("keys s1 [Down, Enter]" in fake.calls)
        }
    }

    @Test
    fun closeShowsClosingAndCloseFailedKeepsTheSessionLive() {
        val fake = FakeCBox()
        model(fake) { m ->
            m.refresh()
            m.close("s1").join()
            val s = m.ui.value.store.sessions["s1"]!!
            assertEquals(CBoxState.Closing, s.state)
            assertFalse(s.state.canStop)
            assertTrue(s.state.isLive)
            assertEquals("Claude is stopping…", m.ui.value.sendBlock(s))
            // A 202 without a body still shows closing.
            fake.change("s1") { it.copy(state = CBoxState.Idle) }
            m.refresh()
            fake.closeReply = { null }
            m.close("s1").join()
            assertEquals(CBoxState.Closing, m.ui.value.store.sessions["s1"]!!.state)
            // A retried stop that fails again: 500 close_failed → the error and "Retry close", still tracked.
            fake.change("s1") { it.copy(state = CBoxState.Closing) }
            m.refresh()
            fake.httpFail = "close" to CBoxHttpException(500, "close_failed", cboxError(500, """{"error":"close_failed"}""")!!)
            m.close("s1").join()
            val failed = m.ui.value.store.sessions["s1"]!!
            assertEquals(CBoxState.Closing, failed.state)
            assertTrue(failed.canRetryClose)
            assertEquals("Couldn't stop Claude on the PC. Try again.", failed.closeError)
            assertEquals("Couldn't stop Claude on the PC. Try again.", m.ui.value.error)
            assertTrue(m.ui.value.busy.isEmpty())
        }
    }

    @Test
    fun openOnPcOnlyWhileTheViewerIsAvailable() {
        val fake = FakeCBox()
        model(fake) { m ->
            m.refresh()
            assertFalse(m.ui.value.store.viewerAvailable(m.ui.value.store.sessions.getValue("s1")))
            assertNull(m.showOnPc("s1"))
            assertTrue(fake.calls.none { it.startsWith("show") })
            fake.viewer = true
            m.refresh()
            assertTrue(m.ui.value.store.viewerAvailable(m.ui.value.store.sessions.getValue("s1")))
            m.showOnPc("s1")!!.join()
            assertTrue("show s1" in fake.calls)
            // A session cached with `false` doesn't override fresher health (sync asks health after the list).
            fake.change("s1") { it.copy(viewerAvailable = false) }
            m.refresh()
            assertTrue(m.ui.value.store.viewerAvailable(m.ui.value.store.sessions.getValue("s1")))
            // Health goes down: no Open on PC, whatever the session said.
            fake.change("s1") { it.copy(viewerAvailable = true) }
            fake.viewer = false
            m.refresh()
            assertNull(m.showOnPc("s1"))
            // A refused show (the listener died since) turns the button off.
            fake.viewer = true
            m.refresh()
            fake.httpFail = "show" to CBoxHttpException(409, "viewer_unavailable", cboxError(409, """{"error":"viewer_unavailable"}""")!!)
            m.showOnPc("s1")!!.join()
            assertFalse(m.ui.value.store.viewerAvailable(m.ui.value.store.sessions.getValue("s1")))
            assertEquals("Open on PC isn't available right now.", m.ui.value.error)
        }
    }

    @Test
    fun loadOlderPagesBeforeTheOldestSeqUntilHasMoreIsFalse() {
        val fake = FakeCBox()
        fake.history["s1"] = (1..(ClaudeBoxModel.PAGE + 30)).map { msg("m$it", it) }
        model(fake) { m ->
            m.refresh()
            assertEquals(ClaudeBoxModel.PAGE, m.ui.value.store.messages("s1").size)
            assertTrue(m.ui.value.store.hasMore("s1"))
            m.loadOlder("s1")
            settle()
            assertTrue("session s1 before=31 limit=${ClaudeBoxModel.PAGE}" in fake.calls)
            assertEquals(ClaudeBoxModel.PAGE + 30, m.ui.value.store.messages("s1").size)
            assertEquals("m1", m.ui.value.store.messages("s1").first().id)
            assertFalse(m.ui.value.store.hasMore("s1"))
            val calls = fake.calls.size
            m.loadOlder("s1")
            settle()
            assertEquals(calls, fake.calls.size)
        }
    }

    @Test
    fun failuresBecomeAnErrorLineAndClearBusy() {
        val fake = FakeCBox()
        model(fake) { m ->
            m.refresh()
            fake.fail = "Too many live Claude sessions. Close one first."
            var created = false
            m.create("C:\\Users\\User", "opus", "low", null) { created = true }.join()
            assertFalse("the sheet stays open on failure", created)
            assertEquals("Too many live Claude sessions. Close one first.", m.ui.value.error)
            assertTrue(m.ui.value.busy.isEmpty())
            m.dismissError()
            assertNull(m.ui.value.error)
        }
    }

    @Test
    fun createSelectsTheNewTabAndEchoesItsFirstMessageWithAClientId() {
        val fake = FakeCBox()
        model(fake) { m ->
            m.refresh()
            var created = false
            m.create("C:\\Users\\User", "sonnet", "medium", "hi") { created = true }.join()
            assertTrue(created)
            assertEquals("c:s2", m.ui.value.current?.key)
            assertEquals(listOf("c:s1", "c:s2"), m.ui.value.tabs.map { it.key })
            val echo = m.ui.value.store.messages("s2").single()
            assertEquals("hi", echo.text)
            assertNotNull(echo.clientId)
            assertTrue("create C:\\Users\\User sonnet medium hi true" in fake.calls)
            m.create("C:\\Users\\User", "sonnet", "medium", null).join()
            assertTrue("an empty create has a client_id too", "create C:\\Users\\User sonnet medium null true" in fake.calls)
        }
    }

    /** Round 4: an empty create (no first message) is retried with the same client_id too: the PC dedupes by it. */
    @Test
    fun aRetriedEmptyCreateReusesItsClientId() {
        val fake = FakeCBox()
        model(fake) { m ->
            m.refresh()
            fake.fail = "timeout"
            m.create("C:\\Users\\User", "sonnet", "medium", null).join()
            val first = fake.createClientId
            assertNotNull(first)
            fake.fail = null
            m.create("C:\\Users\\User", "sonnet", "medium", null).join()
            assertEquals(first, fake.createClientId)
            m.create("C:\\Users\\User", "sonnet", "medium", null).join()
            assertNotEquals(first, fake.createClientId)
        }
    }

    /** Round-3 P2: a create that failed (or lost its reply) is retried with the same client_id, so the PC makes one
     *  tab; a different create gets a new one. */
    @Test
    fun aRetriedCreateReusesItsClientId() {
        val fake = FakeCBox()
        model(fake) { m ->
            m.refresh()
            fake.fail = "timeout"
            m.create("C:\\Users\\User", "sonnet", "medium", "hi").join()
            val first = fake.createClientId
            assertNotNull(first)
            fake.fail = null
            m.create("C:\\Users\\User", "sonnet", "medium", "hi").join()
            assertEquals(first, fake.createClientId)
            m.create("C:\\Users\\User", "sonnet", "medium", "hi").join()
            assertNotEquals("after a success the next create is a new one", first, fake.createClientId)
            fake.fail = "timeout"
            m.create("C:\\Users\\User", "sonnet", "medium", "hi").join()
            val failed = fake.createClientId
            fake.fail = null
            m.create("C:\\Users\\User", "opus", "medium", "hi").join()
            assertNotEquals("other parameters: a new create", failed, fake.createClientId)
        }
    }

    @Test
    fun archiveHidesTheTabAndUnarchiveBringsItBack() {
        val fake = FakeCBox()
        model(fake) { m ->
            m.refresh()
            m.select("c:s1")
            m.archive("s1").join()
            assertTrue(m.ui.value.tabs.isEmpty())
            assertEquals(listOf("s1"), m.ui.value.store.history.map { it.id })
            m.unarchive("s1").join()
            assertEquals("c:s1", m.ui.value.current?.key)
        }
    }

    @Test
    fun draftsSurviveTabSwitches() {
        val fake = FakeCBox().apply { two() }
        model(fake) { m ->
            m.refresh()
            m.setDraft("s1", "half a thought")
            m.select("c:s2")
            m.select("c:s1")
            assertEquals("half a thought", m.ui.value.draft("s1"))
            m.setDraft("s1", "")
            assertFalse("s1" in m.ui.value.drafts)
        }
    }

    // ---- fix round 2 ----

    @Test
    fun theSendRepliesDeliveryStateReplacesTheEcho() {
        val fake = FakeCBox()
        model(fake) { m ->
            m.refresh()
            fake.replyDelivery = CBoxMessage.Delivery.Delivered
            m.send("s1", "one")!!.join()
            val sent = m.ui.value.store.messages("s1").last()
            assertFalse("the PC copy replaced the echo", sent.isLocal)
            assertEquals(UserTurnState.Sent, userTurnState(sent))
            // The PC accepted but couldn't type it: failed with its reason and a retry, never stuck on "sending".
            fake.replyDelivery = CBoxMessage.Delivery.Failed
            fake.replyError = "Claude didn't start in time on the PC."
            m.send("s1", "two")!!.join()
            val failed = m.ui.value.store.messages("s1").last()
            assertEquals(UserTurnState.Failed, userTurnState(failed))
            assertEquals("Claude didn't start in time on the PC.", failed.error)
            fake.replyDelivery = CBoxMessage.Delivery.Pending
            fake.replyError = null
            m.retry("s1", failed)
            settle()
            assertEquals(failed.clientId, fake.sent.last().second)
            assertEquals(UserTurnState.Sending, userTurnState(m.ui.value.store.messages("s1").last()))
            assertTrue(m.ui.value.retrying.isEmpty())
        }
    }

    @Test
    fun aLateSendReplyCantDowngradeTheStreamsDeliveredCopy() {
        val fake = FakeCBox()
        model(fake) { m ->
            m.start()
            fake.stream.send(CBoxStreamItem.connected)
            settle()
            fake.actionGate = CompletableDeferred()
            val gate = fake.actionGate!!
            val job = m.send("s1", "fast")!!
            settle()
            val cid = fake.sent.single().second!!
            fake.stream.send(CBoxStreamItem("e1", CBoxEvent.Message("s1",
                CBoxMessage("client-$cid", 2, CBoxMessage.Role.User, "fast", clientId = cid, delivery = CBoxMessage.Delivery.Delivered))))
            settle()
            gate.complete(Unit) // the reply was built while the message was still pending
            job.join()
            assertEquals(listOf(UserTurnState.Sent), m.ui.value.store.messages("s1").filter { it.isUser && it.text == "fast" }.map { userTurnState(it) })
        }
    }

    @Test
    fun aDelayedClose202AfterTheStreamsStoppedLeavesTheSessionStoppedAndUsable() {
        val fake = FakeCBox()
        model(fake) { m ->
            m.start()
            fake.stream.send(CBoxStreamItem.connected)
            settle()
            fake.actionGate = CompletableDeferred()
            val gate = fake.actionGate!!
            val job = m.close("s1")
            settle()
            fake.stream.send(CBoxStreamItem("e1", CBoxEvent.Session(CBoxSession("s1", title = "one", created = 1.0, state = CBoxState.Stopped))))
            settle()
            gate.complete(Unit)
            job.join()
            val s = m.ui.value.store.sessions.getValue("s1")
            assertEquals(CBoxState.Stopped, s.state)
            assertNull("input isn't left disabled", m.ui.value.sendBlock(s))
        }
    }

    @Test
    fun retryCloseCallsCloseAgainAndA202ClearsTheError() {
        val fake = FakeCBox()
        fake.change("s1") { it.copy(state = CBoxState.Closing, closeError = "Access denied") }
        model(fake) { m ->
            m.refresh()
            val s = m.ui.value.store.sessions.getValue("s1")
            assertTrue(s.canRetryClose)
            assertEquals("Claude didn't stop. Retry close", m.ui.value.sendBlock(s))
            fake.closeReply = { null } // 202 without a body: the retry is running
            m.close("s1").join()
            assertTrue("close s1" in fake.calls)
            val after = m.ui.value.store.sessions.getValue("s1")
            assertEquals(CBoxState.Closing, after.state)
            assertFalse(after.canRetryClose)
        }
    }

    @Test
    fun aBlockedRegistryIsAnErrorStateWithRetryNeverAnEmptyList() {
        val fake = FakeCBox()
        model(fake) { m ->
            fake.blocked = true
            m.refresh()
            assertFalse(m.ui.value.loaded)
            assertEquals("The PC can't read its Claude session list right now.", m.ui.value.blocked)
            assertTrue("no snapshot without a list", fake.calls.none { it.startsWith("session ") })
            fake.blocked = false
            m.retryList().join()
            assertNull(m.ui.value.blocked)
            assertTrue(m.ui.value.loaded)
            assertEquals(listOf("c:s1"), m.ui.value.tabs.map { it.key })
            // Blocked again after it loaded: the tabs and their messages stay.
            fake.blocked = true
            m.refresh()
            assertNotNull(m.ui.value.blocked)
            assertEquals(listOf("c:s1"), m.ui.value.tabs.map { it.key })
            assertEquals(listOf("hello"), m.ui.value.store.messages("s1").map { it.text })
            assertNull("not an action error line", m.ui.value.error)
            // No snapshot is attempted while blocked (it would 503 too).
            val snaps = fake.calls.count { it.startsWith("session ") }
            m.ensureLoaded("s1")
            settle()
            assertEquals(snaps, fake.calls.count { it.startsWith("session ") })
        }
    }

    @Test
    fun aBlockedRegistryOnTheStreamsFirstSyncDoesntDropTheStream() {
        val fake = FakeCBox()
        fake.blocked = true
        model(fake) { m ->
            m.start()
            fake.stream.send(CBoxStreamItem.connected)
            settle()
            assertEquals(Link.Live, m.ui.value.link)
            assertNotNull(m.ui.value.blocked)
            assertEquals(1, fake.calls.count { it.startsWith("events") })
        }
    }

    @Test
    fun anOlderPageThatLandsAfterAResetIsDropped() {
        val fake = FakeCBox()
        fake.history["s1"] = (1..(ClaudeBoxModel.PAGE + 30)).map { msg("m$it", it) }
        model(fake) { m ->
            m.start()
            fake.stream.send(CBoxStreamItem.connected)
            settle()
            assertTrue(m.ui.value.store.hasMore("s1"))
            fake.gate = CompletableDeferred()
            val gate = fake.gate!!
            m.loadOlder("s1")
            settle()
            fake.history["s1"] = (101..(ClaudeBoxModel.PAGE + 130)).map { msg("m$it", it) } // the PC's history moved on
            fake.stream.send(CBoxStreamItem("r", CBoxEvent.Reset))
            settle()
            gate.complete(Unit)
            settle()
            val ids = m.ui.value.store.messages("s1").map { it.id }
            assertTrue("the stale page didn't repopulate history", "m1" !in ids)
            assertTrue(m.ui.value.busy.isEmpty())
        }
    }

    @Test
    fun aChoiceSendsTheRevisionOfTheCardIkoTappedNotANewerOne() {
        val fake = FakeCBox()
        model(fake) { m ->
            fake.change("s1") { it.copy(state = CBoxState.Waiting, prompt = waiting(4)) }
            m.refresh()
            val drawn = m.ui.value.store.sessions.getValue("s1").prompt!!
            // A newer prompt reaches the store before the tap is handled.
            fake.change("s1") { it.copy(prompt = waiting(5)) }
            m.refresh()
            m.choose("s1", drawn, drawn.options[0])
            settle()
            assertTrue("choose s1 4 yes" in fake.calls)
        }
    }

    @Test
    fun aCreateReplyCantReplaceTheStreamsConfirmedFirstMessage() {
        val fake = FakeCBox()
        model(fake) { m ->
            m.start()
            fake.stream.send(CBoxStreamItem.connected)
            settle()
            fake.createGate = CompletableDeferred()
            val gate = fake.createGate!!
            val job = m.create("C:\\Users\\User", "sonnet", "medium", "hi")
            settle()
            val cid = fake.createClientId!!
            // Before the (slow) create reply: the stream brings the session working and the delivered transcript row.
            fake.stream.send(CBoxStreamItem("e1", CBoxEvent.Session(CBoxSession("s2", created = 2.0, state = CBoxState.Working))))
            fake.stream.send(CBoxStreamItem("e2", CBoxEvent.Message("s2",
                CBoxMessage("t1", 1, CBoxMessage.Role.User, "hi", clientId = cid, delivery = CBoxMessage.Delivery.Delivered))))
            settle()
            gate.complete(Unit) // the reply says starting + pending
            job.join()
            assertEquals(listOf("t1"), m.ui.value.store.messages("s2").map { it.id })
            assertEquals(UserTurnState.Sent, userTurnState(m.ui.value.store.messages("s2").single()))
            assertEquals(CBoxState.Working, m.ui.value.store.sessions.getValue("s2").state)
            assertEquals("c:s2", m.ui.value.current?.key)
        }
    }

    @Test
    fun anAgentWithoutAReplyMessageStillGetsAnEcho() {
        val fake = FakeCBox()
        fake.replyDelivery = null
        model(fake) { m ->
            m.refresh()
            m.create("C:\\Users\\User", "sonnet", "medium", "hi").join()
            val echo = m.ui.value.store.messages("s2").single()
            assertTrue(echo.isLocal)
            assertEquals(UserTurnState.Sending, userTurnState(echo))
        }
    }

    // ---- tab lifecycle (1.6) ----

    @Test
    fun endSessionHidesTheTabAtOnceAndOpensTheNeighbour() {
        val fake = FakeCBox().apply { two() }
        model(fake) { m ->
            m.refresh()
            m.select("c:s2")
            val gate = CompletableDeferred<Unit>()
            fake.patchGate = gate
            val job = m.endSession("s2")
            settle()
            assertTrue("patch s2 null true" in fake.calls)
            assertEquals("gone while the PC still closes it", listOf("c:s1"), m.ui.value.tabs.map { it.key })
            assertEquals("c:s1", m.ui.value.current?.key)
            gate.complete(Unit)
            job.join()
            assertEquals(CBoxState.Archived, m.ui.value.store.sessions["s2"]?.state)
            assertTrue(m.ui.value.closing.isEmpty())
            assertEquals(listOf("c:s1"), m.ui.value.tabs.map { it.key })
        }
    }

    @Test
    fun endSessionUsesTheEndRouteAndSaysSessionEnded() {
        val fake = FakeCBox().apply { two(); endState = CBoxState.Archived }
        model(fake) { m ->
            m.refresh()
            m.endSession("s2").join()
            assertTrue("end s2" in fake.calls)
            assertEquals("the PC archived it: nothing more to do", 0, fake.calls.count { it.startsWith("patch") })
            assertEquals(listOf("c:s1"), m.ui.value.tabs.map { it.key })
            assertEquals("Session ended", m.ui.value.notice?.text)
            assertNull(m.ui.value.error)
        }
    }

    /** reference app: a session the PC left in the list unarchived is archived here, so it never lingers as a stopped tab. */
    @Test
    fun anEndedSessionThePcStillListsIsArchived() {
        val fake = FakeCBox().apply { two(); endState = CBoxState.Stopped }
        model(fake) { m ->
            m.refresh()
            m.endSession("s2").join()
            assertEquals(listOf("end s2", "patch s2 null true"), fake.calls.filter { it.startsWith("end") || it.startsWith("patch") })
            assertEquals(CBoxState.Archived, m.ui.value.store.sessions["s2"]?.state)
            assertEquals(listOf("c:s1"), m.ui.value.tabs.map { it.key })
        }
    }

    /** 1.23.0: the PC closes a PC chat's tab and answers `stopped`; archiving it would be refused (409). */
    @Test
    fun anEndedPcChatIsNotArchivedAndLeavesTheTabs() {
        val fake = FakeCBox().apply { two(); endState = CBoxState.Stopped; change("s2") { it.copy(source = CBoxSource.Computer, canEnd = true) } }
        model(fake) { m ->
            m.refresh()
            m.select("c:s2")
            m.endSession("s2").join()
            assertEquals(listOf("end s2"), fake.calls.filter { it.startsWith("end") || it.startsWith("patch") })
            assertEquals(listOf("c:s1"), m.ui.value.tabs.map { it.key })
            assertEquals("Session ended", m.ui.value.notice?.text)
            assertNull(m.ui.value.error)
        }
    }

    @Test
    fun aFailedEndShowsTheErrorAndNoNotice() {
        val fake = FakeCBox().apply { two(); endState = CBoxState.Archived }
        model(fake) { m ->
            m.refresh()
            fake.httpFail = "end" to CBoxHttpException(500, "close_failed", "Couldn't stop Claude on the PC. Try again.")
            m.endSession("s2").join()
            assertEquals("Couldn't stop Claude on the PC. Try again.", m.ui.value.error)
            assertNull(m.ui.value.notice)
            assertEquals(listOf("c:s1", "c:s2"), m.ui.value.tabs.map { it.key })
        }
    }

    @Test
    fun dismissNoticeClearsOnlyThatNotice() {
        val fake = FakeCBox().apply { two() }
        model(fake) { m ->
            m.refresh()
            m.endSession("s1").join()
            val first = m.ui.value.notice!!
            m.endSession("s2").join()
            val second = m.ui.value.notice!!
            assertTrue(first.id != second.id)
            m.dismissNotice(first.id)
            assertEquals(second, m.ui.value.notice)
            m.dismissNotice(second.id)
            assertNull(m.ui.value.notice)
        }
    }

    /** r164-a P2-2: reference app "Shown on the reference app": a show the PC accepted says so; a refused one doesn't. */
    @Test
    fun showOnPcSaysShownOnThePcOnlyOnSuccess() {
        val fake = FakeCBox().apply { viewer = true }
        model(fake) { m ->
            m.refresh()
            m.showOnPc("s1")!!.join()
            assertEquals("Shown on the PC", m.ui.value.notice?.text)
            m.dismissNotice(m.ui.value.notice!!.id)
            fake.httpFail = "show" to CBoxHttpException(503, "unavailable", "Could not open the window on the PC")
            m.showOnPc("s1")!!.join()
            assertNull(m.ui.value.notice)
            assertEquals("Could not open the window on the PC", m.ui.value.error)
        }
    }

    /** r164-a P3-1: End's success callback (the screen's raw.forget) runs only when the End went through. */
    @Test
    fun endSessionCallsOnEndedOnlyOnSuccess() {
        val fake = FakeCBox().apply { two(); endState = CBoxState.Archived }
        model(fake) { m ->
            m.refresh()
            var ended = 0
            fake.httpFail = "end" to CBoxHttpException(500, "close_failed", "Couldn't stop Claude on the PC. Try again.")
            m.endSession("s2") { ended++ }.join()
            assertEquals("a refused End leaves the tab as it was", 0, ended)
            m.endSession("s2") { ended++ }.join()
            assertEquals(1, ended)
            // Already gone on the PC (404) counts as ended too.
            fake.httpFail = "end" to CBoxHttpException(404, "not_found", "gone")
            m.endSession("s1") { ended++ }.join()
            assertEquals(2, ended)
        }
    }

    /** r164-a P3-3: a notice is stale after NOTICE_TTL (never shown late), and leaving the screen drops it. */
    @Test
    fun noticesExpireByTimeAndStopDropsThem() = runBlocking {
        val fake = FakeCBox().apply { two(); endState = CBoxState.Archived }
        var clock = 100.0
        val m = ClaudeBoxModel(fake, this) { clock }
        m.refresh()
        m.endSession("s2").join()
        val n = m.ui.value.notice!!
        assertEquals(100.0, n.at, 0.0)
        assertTrue(m.isFresh(n))
        clock += ClaudeBoxModel.NOTICE_TTL - 0.5
        assertTrue(m.isFresh(n))
        clock += 1.0
        assertFalse("too old to show", m.isFresh(n))
        m.stop()
        assertNull("leaving the screen drops it", m.ui.value.notice)
    }

    @Test
    fun aDoubleTapOnEndSessionSendsOneEnd() {
        val fake = FakeCBox().apply { two() }
        model(fake) { m ->
            m.refresh()
            val gate = CompletableDeferred<Unit>()
            fake.patchGate = gate
            val first = m.endSession("s2")
            val second = m.endSession("s2") // same frame: before the first coroutine even ran
            settle()
            gate.complete(Unit)
            first.join(); second.join()
            assertEquals(1, fake.calls.count { it == "patch s2 null true" })
            assertTrue(m.ui.value.error == null)
            // Once it finished, a later end (e.g. after a refusal) goes through again.
            m.endSession("s1").join()
            assertEquals(1, fake.calls.count { it == "patch s1 null true" })
        }
    }

    @Test
    fun endingABackgroundTabKeepsTheOpenOne() {
        val fake = FakeCBox().apply { two() }
        model(fake) { m ->
            m.refresh()
            m.select("c:s2")
            m.endSession("s1").join()
            assertEquals("c:s2", m.ui.value.current?.key)
            assertEquals(listOf("c:s2"), m.ui.value.tabs.map { it.key })
        }
    }

    @Test
    fun aRefusedEndBringsTheTabBackSelectedWithTheError() {
        val fake = FakeCBox().apply { two() }
        model(fake) { m ->
            m.refresh()
            m.select("c:s2")
            fake.httpFail = "patch" to CBoxHttpException(409, "busy", "The session is busy")
            m.endSession("s2").join()
            assertEquals(listOf("c:s1", "c:s2"), m.ui.value.tabs.map { it.key })
            assertEquals("c:s2", m.ui.value.current?.key)
            assertEquals("The session is busy", m.ui.value.error)
            assertTrue(m.ui.value.closing.isEmpty())
        }
    }

    @Test
    fun endingASessionThePcNoLongerHasJustClosesTheTab() {
        val fake = FakeCBox()
        model(fake) { m ->
            m.refresh()
            fake.httpFail = "patch" to CBoxHttpException(404, "not_found", "Not found")
            m.endSession("s1").join()
            assertTrue(m.ui.value.tabs.isEmpty())
            assertNull(m.ui.value.error)
        }
    }
}
