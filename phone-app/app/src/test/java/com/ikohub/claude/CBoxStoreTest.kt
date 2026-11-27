package com.ikohub.claude

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CBoxStoreTest {
    private fun item(id: String?, e: CBoxEvent) = CBoxStreamItem(id, e)
    private fun msg(id: String, seq: Int, role: CBoxMessage.Role = CBoxMessage.Role.Assistant, text: String = "",
                    status: CBoxMessage.Status = CBoxMessage.Status.Done) =
        CBoxMessage(id, seq, role, text, status, created = seq.toDouble())

    private fun CBoxStore.feed(id: String?, e: CBoxEvent) = apply(item(id, e), 0.0)

    @Test
    fun sseFixtureStreamDecodes() {
        val items = CBoxStreamItem.decode(SseParser().feed(fixture("events.sse")))
        assertEquals(listOf("10", "11", "12", "13", "15"), items.map { it.id })
        assertTrue(items[0].event is CBoxEvent.Session)
        assertEquals(CBoxState.Waiting, (items[1].event as CBoxEvent.Status).state)
        assertEquals("hi", (items[2].event as CBoxEvent.Message).message.text)
        assertEquals(CBoxNode.AI.Agy, (items[3].event as CBoxEvent.Tree).nodes.single().ai)
        assertEquals(CBoxEvent.Reset, items[4].event)
    }

    @Test
    fun sseSplitAnywhereGivesTheSameFrames() {
        val raw = fixture("events.sse")
        val whole = SseParser().feed(raw)
        val p = SseParser()
        val oneByOne = raw.flatMap { p.feed(it.toString()) }
        assertEquals(whole, oneByOne)
        val crlf = SseParser().feed(raw.replace("\n", "\r\n"))
        assertEquals(whole, crlf)
    }

    @Test
    fun sseJoinsDataLinesAndIgnoresComments() {
        val frames = SseParser().feed(": hi\nevent: x\ndata: a\ndata:b\nid: 9\n\n: heartbeat\n\n")
        assertEquals(listOf(SseFrame("x", "a\nb", "9")), frames)
    }

    @Test
    fun listThenSnapshotThenEvents() {
        var st = CBoxStore().apply(CBoxJson.sessionList(fixture("sessions.json")), localNow = 1763760200.0)
        assertEquals(3, st.sessions.size)
        assertEquals(0.25, st.skew, 0.001)
        assertEquals(3, st.cwds.size)
        val snap = CBoxJson.snapshot(fixture("snapshot.json"))
        st = st.apply(snap, localNow = 1763760090.0)
        assertEquals(10.0, st.skew, 0.001)
        assertNull("only the stream moves the cursor", st.cursor)
        assertTrue(st.isLoaded(snap.session.id))
        val sid = snap.session.id
        assertEquals(listOf("m-user-1", "m-asst-1"), st.messages(sid).map { it.id })
        assertEquals(2, st.tree(sid).size)
        assertEquals(1, st.sessions[sid]!!.agentsRunning)
    }

    @Test
    fun messageUpsertByIdAndCursorAdvance() {
        var st = CBoxStore().upsert(CBoxSession("s1", state = CBoxState.Working))
        st = st.feed("1", CBoxEvent.Message("s1", msg("a", 2, text = "Look", status = CBoxMessage.Status.Streaming))).store
        st = st.feed("2", CBoxEvent.Message("s1", msg("u", 1, CBoxMessage.Role.User, "hi"))).store
        st = st.feed("3", CBoxEvent.Message("s1", msg("a", 2, text = "Looked."))).store
        assertEquals(listOf("u", "a"), st.messages("s1").map { it.id })
        assertEquals("Looked.", st.messages("s1")[1].text)
        assertEquals(CBoxMessage.Status.Done, st.messages("s1")[1].status)
        assertEquals("3", st.cursor)
        st = st.apply(CBoxStreamItem.connected, 0.0).store
        st = st.feed(null, CBoxEvent.Session(CBoxSession("s1", state = CBoxState.Idle))).store
        assertEquals("3", st.cursor)
        assertEquals(CBoxState.Idle, st.sessions["s1"]!!.state)
    }

    @Test
    fun statusUpdatesStateActivityAndPromptOnly() {
        var st = CBoxStore().upsert(CBoxSession("s1", title = "keep", state = CBoxState.Working, activity = "✻ old"))
        val p = CBoxPrompt(CBoxPrompt.Kind.Permission, "Apply?", options = listOf(CBoxOption("1", "Yes")))
        val step = st.feed("5", CBoxEvent.Status("s1", CBoxState.Waiting, null, p))
        assertFalse(step.refetch)
        st = step.store
        assertEquals(CBoxState.Waiting, st.sessions["s1"]!!.state)
        assertNull(st.sessions["s1"]!!.activity)
        assertEquals(p, st.sessions["s1"]!!.prompt)
        assertEquals("keep", st.sessions["s1"]!!.title)
        st = st.feed("6", CBoxEvent.Status("s1", CBoxState.Working, "✻ new", null)).store
        assertNull(st.sessions["s1"]!!.prompt)
        assertEquals("✻ new", st.sessions["s1"]!!.activity)
    }

    @Test
    fun unknownSessionAsksForRefetch() {
        val st = CBoxStore()
        assertTrue(st.feed("1", CBoxEvent.Status("nope", CBoxState.Idle, null, null)).refetch)
        val m = st.feed("2", CBoxEvent.Message("nope", msg("m", 1)))
        assertTrue(m.refetch)
        assertEquals(1, m.store.messages("nope").size)
    }

    @Test
    fun resetResumesFromItsIdAndInvalidatesEverySnapshot() {
        var st = CBoxStore().upsert(CBoxSession("a")).upsert(CBoxSession("b"))
            .apply(CBoxSnapshot(CBoxSession("a"), listOf(msg("m", 1))), 0.0)
            .apply(CBoxSnapshot(CBoxSession("b")), 0.0)
            .beginFetch("a", 7)
            .feed("9", CBoxEvent.Session(CBoxSession("a"))).store
        assertEquals("9", st.cursor)
        val step = st.feed("b-10", CBoxEvent.Reset)
        assertTrue(step.refetch)
        st = step.store
        assertEquals("b-10", st.cursor)
        assertTrue(st.loaded.isEmpty())
        assertTrue("in-flight fetches are dropped", st.fetches.isEmpty())
        assertEquals("cached text stays visible until refetched", 1, st.messages("a").size)
        // The dropped fetch's reply (taken before the gap) is ignored.
        st = st.finishSnapshot(CBoxSnapshot(CBoxSession("a"), listOf(msg("old", 1))), 7, 0.0)
        assertFalse(st.isLoaded("a"))
        assertEquals(listOf("m"), st.messages("a").map { it.id })
    }

    @Test
    fun listDropsDataOfVanishedSessionsButKeepsArchived() {
        var st = CBoxStore()
            .upsert(CBoxSession("gone")).upsert(CBoxSession("arch", state = CBoxState.Archived))
            .upsert(msg("m", 1), "gone").upsert(msg("m", 1), "arch")
        st = st.apply(CBoxSessionList(listOf(CBoxSession("new"))), 0.0)
        assertEquals(setOf("arch", "new"), st.sessions.keys)
        assertTrue(st.messages("gone").isEmpty())
        assertEquals(1, st.messages("arch").size)
        assertEquals(setOf("new"), st.apply(CBoxSessionList(listOf(CBoxSession("new"))), 0.0, keepArchived = false).sessions.keys)
    }

    @Test
    fun openingHistoryKeepsLivePcChatsTheirDataAndTheSendSwitch() {
        val pc1 = CBoxSession("pc-1", source = CBoxSource.Computer, state = CBoxState.Working)
        val pc2 = CBoxSession("pc-2", source = CBoxSource.Computer, state = CBoxState.Idle)
        var st = CBoxStore()
            .apply(CBoxSessionList(listOf(CBoxSession("phone"), pc1, pc2), computerSend = false), 0.0)
            .upsert(msg("m", 1), "pc-1").upsert(msg("m", 1), "pc-2")
        // History (archived=1): no PC rows, no computer_send (parsed as the default).
        st = st.apply(CBoxSessionList(listOf(CBoxSession("old", state = CBoxState.Archived))), 0.0, keepArchived = false, keep = "pc-1")
        assertEquals(setOf("old", "pc-1", "pc-2"), st.sessions.keys)
        assertEquals(CBoxState.Working, st.sessions.getValue("pc-1").state)
        assertEquals(CBoxState.Idle, st.sessions.getValue("pc-2").state)
        assertEquals(1, st.messages("pc-1").size)
        assertEquals(1, st.messages("pc-2").size)
        assertFalse("the kill switch survives History", st.computerSend)
        // The live list still drops a PC chat that ended (only the open one stays, as stopped).
        st = st.apply(CBoxSessionList(listOf(CBoxSession("phone")), computerSend = true), 0.0, keep = "pc-1")
        assertEquals(setOf("old", "phone", "pc-1"), st.sessions.keys)
        assertEquals(CBoxState.Stopped, st.sessions.getValue("pc-1").state)
        assertTrue(st.computerSend)
    }

    @Test
    fun echoIsReplacedByTheServerUserMessage() {
        var st = CBoxStore(skew = 5.0).upsert(CBoxSession("s1")).upsert(msg("a", 3), "s1")
        st = st.echo("do it", "s1", 100.0)
        val local = st.messages("s1").last()
        assertTrue(local.isLocal)
        assertEquals(4, local.seq)
        assertEquals(105.0, local.created, 0.0)
        st = st.feed("1", CBoxEvent.Message("s1", msg("u9", 4, CBoxMessage.Role.User, "do it"))).store
        assertEquals(listOf("a", "u9"), st.messages("s1").map { it.id })
        // A different text keeps the echo.
        st = st.echo("again", "s1", 100.0).feed("2", CBoxEvent.Message("s1", msg("u10", 5, CBoxMessage.Role.User, "other"))).store
        assertEquals(1, st.messages("s1").count { it.isLocal })
    }

    @Test
    fun olderPageMergesAndExistingIdsWin() {
        var st = CBoxStore().upsert(msg("b", 5, text = "new"), "s1")
        st = st.applyOlder(listOf(msg("a", 1), msg("b", 5, text = "stale")), "s1")
        assertEquals(listOf("a", "b"), st.messages("s1").map { it.id })
        assertEquals("new", st.messages("s1")[1].text)
    }

    /** reference app historyTime: an old chat ended just now sorts above a stopped one that was active more recently. */
    @Test
    fun historySortsByTheLaterOfLastActiveAndArchivedAt() {
        var st = CBoxStore()
        st = st.upsert(CBoxSession("old", lastActive = 10.0, state = CBoxState.Archived, archivedAt = 100.0))
        st = st.upsert(CBoxSession("stopped", lastActive = 50.0, state = CBoxState.Stopped))
        st = st.upsert(CBoxSession("legacy", lastActive = 40.0, state = CBoxState.Archived)) // no archived_at: lastActive
        assertEquals(listOf("old", "stopped", "legacy"), st.history.map { it.id })
        assertEquals(100.0, st.sessions.getValue("old").historyTime, 0.0)
        assertEquals(40.0, st.sessions.getValue("legacy").historyTime, 0.0)
    }

    @Test
    fun archivedAtParsesFromSnakeOrCamelAndIsNullWhenMissing() {
        assertEquals(123.5, CBoxJson.session(org.json.JSONObject("""{"id":"a","archived_at":123.5}"""))?.archivedAt)
        assertEquals(7.0, CBoxJson.session(org.json.JSONObject("""{"id":"a","archivedAt":7}"""))?.archivedAt)
        assertNull(CBoxJson.session(org.json.JSONObject("""{"id":"a","archived_at":null}"""))?.archivedAt)
    }

    /** Review P2: Claude chats running on the PC don't count against the phone's New chat cap (the agent's doesn't either). */
    @Test
    fun computerChatsDontCountAgainstTheLiveLimit() {
        var st = CBoxStore()
        st = st.upsert(CBoxSession("a", created = 1.0, state = CBoxState.Idle))
        st = st.upsert(CBoxSession("pc-x", created = 2.0, state = CBoxState.Working, source = CBoxSource.Computer))
        st = st.upsert(CBoxSession("pc-y", created = 3.0, state = CBoxState.Waiting, source = CBoxSource.Computer))
        assertEquals(1, st.liveCount)
        st = st.apply(CBoxSessionList(st.sessions.values.toList(), liveLimit = 2), 0.0)
        assertTrue("1 phone chat of 2, PC chats ignored", st.canCreate)
    }

    @Test
    fun tabOrderHistoryAndLimits() {
        var st = CBoxStore()
        for ((id, created, state) in listOf(Triple("c", 3.0, CBoxState.Idle), Triple("a", 1.0, CBoxState.Working),
                Triple("b", 1.0, CBoxState.Stopped), Triple("z", 0.0, CBoxState.Archived))) {
            st = st.upsert(CBoxSession(id, created = created, lastActive = created * 10, state = state))
        }
        assertEquals(listOf("a", "b", "c"), st.tabs.map { it.id })
        assertEquals(listOf("b", "z"), st.history.map { it.id })
        assertEquals(2, st.liveCount)
        assertTrue(st.canCreate)
        st = st.apply(CBoxSessionList(st.sessions.values.toList(), liveLimit = 2), 0.0)
        assertFalse(st.canCreate)
        assertEquals(setOf("a", "b", "c", "z"), st.sessions.keys)
        assertEquals(setOf("a", "c", "z"), st.remove("b").sessions.keys)
    }

    @Test
    fun treeEventSetsSkewAndReplacesNodes() {
        var st = CBoxStore().upsert(CBoxSession("s1"))
        st = st.apply(item("1", CBoxEvent.Tree("s1", listOf(CBoxNode("n1"), CBoxNode("n2")), now = 50.0)), localNow = 47.0).store
        assertEquals(3.0, st.skew, 0.0)
        st = st.apply(item("2", CBoxEvent.Tree("s1", listOf(CBoxNode("n3")), now = 0.0)), localNow = 1.0).store
        assertEquals(listOf("n3"), st.tree("s1").map { it.id })
        assertEquals(3.0, st.skew, 0.0)
        assertEquals(103.0, st.serverNow(100.0), 0.0)
    }

    // ---- fix round 1 ----

    @Test
    fun aStreamedMessageAloneNeverMarksASessionLoaded() {
        var st = CBoxStore().upsert(CBoxSession("s2"))
        st = st.feed("1", CBoxEvent.Message("s2", msg("x", 5))).store
        assertFalse(st.isLoaded("s2"))
        assertEquals(1, st.messages("s2").size)
        st = st.apply(CBoxSnapshot(CBoxSession("s2"), listOf(msg("w", 4), msg("x", 5))), 0.0)
        assertTrue(st.isLoaded("s2"))
    }

    @Test
    fun snapshotRepliesMergeEventsAppliedWhileInFlight() {
        var st = CBoxStore().upsert(CBoxSession("s1", state = CBoxState.Idle)).beginFetch("s1", 1)
        st = st.feed("3", CBoxEvent.Message("s1", msg("a", 2, text = "Look", status = CBoxMessage.Status.Streaming))).store
        st = st.feed("4", CBoxEvent.Message("s1", msg("a", 2, text = "Looked."))).store
        st = st.feed("5", CBoxEvent.Status("s1", CBoxState.Working, "✻", null)).store
        st = st.feed("6", CBoxEvent.Tree("s1", listOf(CBoxNode("n1")), 0.0)).store
        // Another session's event isn't buffered for this fetch.
        st = st.upsert(CBoxSession("s9")).feed("7", CBoxEvent.Message("s9", msg("z", 1))).store
        assertEquals(4, st.fetches.getValue("s1").events.size)
        // The snapshot was taken mid-stream: "a" still streaming, session idle, no tree yet.
        val snap = CBoxSnapshot(CBoxSession("s1", state = CBoxState.Idle),
            listOf(msg("u", 1, CBoxMessage.Role.User, "hi"), msg("a", 2, text = "Lo", status = CBoxMessage.Status.Streaming)), cursor = "2")
        st = st.finishSnapshot(snap, 1, 0.0)
        assertEquals(listOf("u", "a"), st.messages("s1").map { it.id })
        assertEquals("Looked.", st.messages("s1")[1].text)
        assertEquals(CBoxState.Working, st.sessions["s1"]!!.state)
        assertEquals(listOf("n1"), st.tree("s1").map { it.id })
        assertEquals("7", st.cursor)
        assertTrue(st.isLoaded("s1"))
        assertFalse(st.isFetching("s1"))
    }

    @Test
    fun aSupersededOrAbortedFetchChangesNothing() {
        var st = CBoxStore().upsert(CBoxSession("s1")).beginFetch("s1", 1).beginFetch("s1", 2)
        val stale = st.finishSnapshot(CBoxSnapshot(CBoxSession("s1"), listOf(msg("old", 1))), 1, 0.0)
        assertEquals(st, stale)
        st = st.abortFetch("s1", 1)
        assertTrue("an older token can't abort the newer fetch", st.isFetching("s1"))
        st = st.abortFetch("s1", 2)
        assertFalse(st.isFetching("s1"))
    }

    @Test
    fun listRepliesKeepStatusEventsThatArrivedMeanwhile() {
        var st = CBoxStore().upsert(CBoxSession("s1", state = CBoxState.Idle)).beginFetch(CBoxStore.LIST, 3)
        st = st.feed("8", CBoxEvent.Status("s1", CBoxState.Waiting, null, CBoxPrompt(title = "Run?"))).store
        st = st.finishList(CBoxSessionList(listOf(CBoxSession("s1", state = CBoxState.Idle))), 3, 0.0)
        assertEquals(CBoxState.Waiting, st.sessions["s1"]!!.state)
        assertEquals("Run?", st.sessions["s1"]!!.prompt?.title)
        assertFalse(st.isFetching(CBoxStore.LIST))
        // A superseded list reply is dropped.
        val before = st.beginFetch(CBoxStore.LIST, 5)
        assertEquals(before, before.finishList(CBoxSessionList(emptyList()), 4, 0.0))
    }

    @Test
    fun oneBubblePerClientId() {
        var st = CBoxStore().upsert(CBoxSession("s1")).upsert(msg("a", 1), "s1")
        st = st.echo("do it", "s1", 0.0, clientId = "c1")
        val echo = st.messages("s1").last()
        assertEquals("local-c1", echo.id)
        assertEquals(CBoxMessage.Delivery.Pending, echo.delivery)
        // The PC's queued row (id = client_id), then its transcript entry: each replaces the previous copy.
        val queued = CBoxMessage("c1", 2, CBoxMessage.Role.User, "do it", clientId = "c1", delivery = CBoxMessage.Delivery.Pending)
        st = st.feed("1", CBoxEvent.Message("s1", queued)).store
        assertEquals(listOf("a", "c1"), st.messages("s1").map { it.id })
        val landed = CBoxMessage("u7", 2, CBoxMessage.Role.User, "do it", clientId = "c1", delivery = CBoxMessage.Delivery.Delivered)
        st = st.feed("2", CBoxEvent.Message("s1", landed)).store
        assertEquals(listOf("a", "u7"), st.messages("s1").map { it.id })
        assertEquals(UserTurnState.Sent, userTurnState(st.messages("s1").last()))
        // A same-text echo with another client_id is a different message and stays.
        st = st.echo("do it", "s1", 0.0, clientId = "c2")
        st = st.feed("3", CBoxEvent.Message("s1", landed)).store
        assertEquals(2, st.messages("s1").count { it.text == "do it" })
    }

    @Test
    fun failEchoTouchesOnlyTheLocalEcho() {
        var st = CBoxStore().upsert(CBoxSession("s1")).echo("x", "s1", 0.0, clientId = "c1")
        st = st.failEcho("s1", "c1", "offline")
        assertEquals(UserTurnState.Failed, userTurnState(st.messages("s1").single()))
        assertEquals("offline", st.messages("s1").single().error)
        st = st.retrying("s1", "c1")
        assertEquals(UserTurnState.Sending, userTurnState(st.messages("s1").single()))
        // Once the PC has its own copy, only the PC changes its delivery.
        st = st.feed("1", CBoxEvent.Message("s1", CBoxMessage("c1", 1, CBoxMessage.Role.User, "x", clientId = "c1",
            delivery = CBoxMessage.Delivery.Pending))).store
        st = st.failEcho("s1", "c1", "timeout")
        assertEquals(CBoxMessage.Delivery.Pending, st.messages("s1").single().delivery)
        // The PC reports failure: retry is offered; a retry doesn't flip the PC's row locally.
        st = st.feed("2", CBoxEvent.Message("s1", CBoxMessage("c1", 1, CBoxMessage.Role.User, "x", clientId = "c1",
            delivery = CBoxMessage.Delivery.Failed, error = "paste failed"))).store
        assertEquals(UserTurnState.Failed, userTurnState(st.messages("s1").single()))
        assertEquals(UserTurnState.Failed, userTurnState(st.retrying("s1", "c1").messages("s1").single()))
        assertEquals(UserTurnState.Sending, userTurnState(st.messages("s1").single(), retrying = true))
        assertEquals(1, st.dropEcho("s1", "c1").messages("s1").size)
    }

    @Test
    fun snapshotKeepsUnconfirmedEchoesAndOlderPages() {
        var st = CBoxStore().upsert(CBoxSession("s1"))
            .apply(CBoxSnapshot(CBoxSession("s1"), listOf(msg("m5", 5), msg("m6", 6)), hasMore = true), 0.0)
            .applyOlder(listOf(msg("m3", 3), msg("m4", 4)), "s1", more = false)
        assertFalse(st.hasMore("s1"))
        assertEquals(3, st.oldestSeq("s1"))
        st = st.echo("pending", "s1", 0.0, clientId = "p1").echo("landed", "s1", 0.0, clientId = "p2")
        // A refetch (window m5..m7) knows p2 but not p1.
        val snap = CBoxSnapshot(CBoxSession("s1"), listOf(msg("m5", 5), msg("m6", 6), msg("m7", 7),
            CBoxMessage("u8", 8, CBoxMessage.Role.User, "landed", clientId = "p2")), hasMore = true)
        st = st.apply(snap, 0.0)
        assertEquals(listOf("m3", "m4", "m5", "m6", "m7", "u8", "local-p1"), st.messages("s1").map { it.id })
        assertFalse("the kept older pages remember there's nothing before them", st.hasMore("s1"))
        // A complete snapshot (has_more false) replaces everything but the unconfirmed echo.
        st = st.apply(CBoxSnapshot(CBoxSession("s1"), listOf(msg("m7", 7)), hasMore = false), 0.0)
        assertEquals(listOf("m7", "local-p1"), st.messages("s1").map { it.id })
    }

    @Test
    fun partialSnapshotThatMissesTheCacheDropsStaleOlderPagesAndNeverMarksOutOfViewCopiesLost() {
        // Cache: seq 401..403 plus the PC's pending copy of c1 (queued while Claude worked), "nothing older" known.
        var st = CBoxStore().upsert(CBoxSession("s1"))
            .apply(CBoxSnapshot(CBoxSession("s1"), listOf(msg("m401", 401), msg("m402", 402), msg("m403", 403),
                CBoxMessage("q-c1", 404, CBoxMessage.Role.User, "go", clientId = "c1", delivery = CBoxMessage.Delivery.Pending)),
                hasMore = false), 0.0)
        assertFalse(st.hasMore("s1"))
        // While away the ring overflowed: the refetch is the newest page 701..702, far past the cache. c1 was typed
        // long ago (its transcript row is below this page), so the page doesn't carry it.
        st = st.apply(CBoxSnapshot(CBoxSession("s1"), listOf(msg("m701", 701), msg("m702", 702)), hasMore = true), 0.0)
        assertEquals("no stale rows below the gap, no lost copy, no stale echo", listOf("m701", "m702"), st.messages("s1").map { it.id })
        assertTrue("has_more comes from the snapshot, so Earlier messages pages before 701", st.hasMore("s1"))
        assertEquals(701, st.oldestSeq("s1"))
    }

    @Test
    fun partialSnapshotStillMarksAPendingCopyInsideItsWindowLost() {
        var st = CBoxStore().upsert(CBoxSession("s1"))
            .apply(CBoxSnapshot(CBoxSession("s1"), listOf(msg("m5", 5), msg("m6", 6),
                CBoxMessage("q-c1", 7, CBoxMessage.Role.User, "go", clientId = "c1", delivery = CBoxMessage.Delivery.Pending)),
                hasMore = true), 0.0)
        // pc-agent restarted: the page covers seq 5.. but has no c1 anywhere.
        st = st.apply(CBoxSnapshot(CBoxSession("s1"), listOf(msg("m5", 5), msg("m6", 6)), hasMore = true), 0.0)
        val lost = st.messages("s1").last()
        assertEquals("local-c1", lost.id)
        assertTrue(lost.isFailed)
        assertEquals(CBoxStore.LOST, lost.error)
        assertEquals(1, st.messages("s1").count { it.clientId == "c1" })
    }

    @Test
    fun overlappingPartialSnapshotKeepsOlderPagesButNotACopyOfAClientIdItCarries() {
        var st = CBoxStore().upsert(CBoxSession("s1"))
            .apply(CBoxSnapshot(CBoxSession("s1"), listOf(msg("m5", 5), msg("m6", 6)), hasMore = true), 0.0)
            .applyOlder(listOf(msg("m3", 3), CBoxMessage("x4", 4, CBoxMessage.Role.User, "hi", clientId = "c")), "s1", more = false)
        // The refetch overlaps (m6) and carries c's transcript row under another id: one bubble, not two.
        st = st.apply(CBoxSnapshot(CBoxSession("s1"), listOf(msg("m6", 6), msg("m7", 7),
            CBoxMessage("u8", 8, CBoxMessage.Role.User, "hi", clientId = "c")), hasMore = true), 0.0)
        assertEquals(listOf("m3", "m5", "m6", "m7", "u8"), st.messages("s1").map { it.id })
        assertFalse(st.hasMore("s1"))
    }

    @Test
    fun queuedCopiesSortBelowLaterTranscriptRows() {
        var st = CBoxStore().upsert(CBoxSession("s1"))
            .apply(CBoxSnapshot(CBoxSession("s1"), listOf(msg("m1", 1),
                CBoxMessage("q-c1", 2, CBoxMessage.Role.User, "queued", clientId = "c1", delivery = CBoxMessage.Delivery.Pending)),
                hasMore = false), 0.0)
            .echo("echo", "s1", 0.0, clientId = "c2")
        // A task notification lands in the transcript after both were queued, with a higher seq than neither.
        st = st.upsert(CBoxMessage("m2", 2, CBoxMessage.Role.User, "task done", created = 5.0), "s1")
            .upsert(msg("m3", 3), "s1")
        assertEquals(listOf("m1", "m2", "m3", "q-c1", "local-c2"), st.messages("s1").map { it.id })
    }

    @Test
    fun aQueuedOrFailedCopyInBothCacheAndPageIsNoOverlap() {
        for (d in listOf(CBoxMessage.Delivery.Pending, CBoxMessage.Delivery.Failed)) {
            // Cache: older pages m3..m4, page m5..m6 and the PC's copy of c1 that isn't in the transcript yet.
            val copy = CBoxMessage("q-c1", 7, CBoxMessage.Role.User, "go", clientId = "c1", delivery = d)
            var st = CBoxStore().upsert(CBoxSession("s1"))
                .apply(CBoxSnapshot(CBoxSession("s1"), listOf(msg("m5", 5), msg("m6", 6), copy), hasMore = true), 0.0)
                .applyOlder(listOf(msg("m3", 3), msg("m4", 4)), "s1", more = false)
            // The ring overflowed while away: the newest page is 701.. and (as always) still carries the copy.
            st = st.apply(CBoxSnapshot(CBoxSession("s1"), listOf(msg("m701", 701), msg("m702", 702), copy.copy(seq = 703)),
                hasMore = true), 0.0)
            assertEquals("$d: the shared copy doesn't bridge the gap", listOf("m701", "m702", "q-c1"), st.messages("s1").map { it.id })
            assertTrue(st.hasMore("s1"))
        }
    }

    @Test
    fun olderPagesDropThePcsQueuedAndFailedCopies() {
        for (d in listOf(CBoxMessage.Delivery.Pending, CBoxMessage.Delivery.Failed)) {
            // Cache: older page m3..m4, page m5..m6 plus a copy of c0 below the next page's first row.
            var st = CBoxStore().upsert(CBoxSession("s1"))
                .apply(CBoxSnapshot(CBoxSession("s1"), listOf(msg("m5", 5), msg("m6", 6),
                    CBoxMessage("q-c0", 5, CBoxMessage.Role.User, "go", clientId = "c0", delivery = d)), hasMore = true), 0.0)
                .applyOlder(listOf(msg("m3", 3), msg("m4", 4)), "s1", more = false)
            // The refetch overlaps (m6) but no longer has c0: the newest page carries every copy the PC still has.
            st = st.apply(CBoxSnapshot(CBoxSession("s1"), listOf(msg("m6", 6), msg("m7", 7), msg("m8", 8)), hasMore = true), 0.0)
            assertEquals("$d: older pages keep transcript rows only", listOf("m3", "m4", "m5", "m6", "m7", "m8"),
                st.messages("s1").map { it.id })
            assertFalse(st.hasMore("s1"))
        }
    }

    private fun queued(id: String, seq: Int, d: CBoxMessage.Delivery, text: String = "next") =
        CBoxMessage(id, seq, CBoxMessage.Role.User, text, created = 100.0 + seq, clientId = "c-$id", delivery = d)

    @Test
    fun autoScrollFollowsTheTranscriptAboveAQueuedOrFailedCopy() {
        for (d in listOf(CBoxMessage.Delivery.Pending, CBoxMessage.Delivery.Failed)) {
            val turn = listOf(CBoxMessage("u1", 1, CBoxMessage.Role.User, "go", created = 10.0, clientId = "c1",
                delivery = CBoxMessage.Delivery.Delivered), msg("a2", 2, text = "Work"))
            val before = CBoxStore.sorted(turn + queued("q", 3, d))
            assertEquals("a2", CBoxStore.lastInTranscript(before)?.id)
            // Claude's reply grows above the copy (which stays last): the key changes, so the chat follows.
            val grown = CBoxStore.sorted(listOf(turn[0], msg("a2", 2, text = "Working on it"), queued("q", 3, d)))
            assertEquals("q", grown.last().id)
            assertTrue("$d: streaming text above the copy scrolls", CBoxStore.followKey(before) != CBoxStore.followKey(grown))
            // A new transcript row above the copy scrolls too.
            val row = CBoxStore.sorted(before + msg("a4", 4, text = "Done"))
            assertTrue(CBoxStore.followKey(before) != CBoxStore.followKey(row))
            // the user's own new copy (a local echo) appears at the bottom: that scrolls as well.
            val echo = CBoxStore.sorted(before + CBoxMessage("local-c9", 5, CBoxMessage.Role.User, "more", clientId = "c9"))
            assertEquals(CBoxStore.lastInTranscript(before), CBoxStore.lastInTranscript(echo))
            assertTrue(CBoxStore.followKey(before) != CBoxStore.followKey(echo))
            // Nothing new: same key (no spurious scroll).
            assertEquals(CBoxStore.followKey(before), CBoxStore.followKey(CBoxStore.sorted(turn + queued("q", 3, d))))
        }
    }

    @Test
    fun workingForCountsFromTheTurnNotAQueuedOrFailedCopy() {
        val u1 = CBoxMessage("u1", 1, CBoxMessage.Role.User, "go", created = 10.0, clientId = "c1",
            delivery = CBoxMessage.Delivery.Delivered)
        val list = CBoxStore.sorted(listOf(u1, msg("a2", 2), queued("q", 3, CBoxMessage.Delivery.Pending),
            queued("f", 4, CBoxMessage.Delivery.Failed),
            CBoxMessage("local-c9", 5, CBoxMessage.Role.User, "more", created = 300.0, clientId = "c9")))
        assertEquals(10.0, CBoxStore.turnStart(list)!!, 0.0)
        // A row typed on the PC (no client id, no delivery) is a turn start too.
        assertEquals(50.0, CBoxStore.turnStart(CBoxStore.sorted(list + CBoxMessage("u6", 6, CBoxMessage.Role.User, "pc", created = 50.0)))!!, 0.0)
        // Untimed: no user row in the transcript, or one without a created time.
        assertNull(CBoxStore.turnStart(listOf(msg("a1", 1), queued("q", 2, CBoxMessage.Delivery.Pending))))
        assertNull(CBoxStore.turnStart(listOf(CBoxMessage("u0", 1, CBoxMessage.Role.User, "x"))))
        assertNull(CBoxStore.lastInTranscript(emptyList()))
    }

    @Test
    fun olderPagesNeverDuplicateAClientId() {
        val st = CBoxStore().upsert(CBoxMessage("u2", 2, CBoxMessage.Role.User, "x", clientId = "c"), "s1")
            .applyOlder(listOf(CBoxMessage("c", 1, CBoxMessage.Role.User, "x", clientId = "c"), msg("m0", 0)), "s1", more = true)
        assertEquals(listOf("m0", "u2"), st.messages("s1").map { it.id })
        assertTrue(st.hasMore("s1"))
    }

    @Test
    fun viewerAvailabilityFollowsTheNewestReportNeverAStaleSessionFlag() {
        var st = CBoxStore().upsert(CBoxSession("s1"))
        assertFalse(st.viewerAvailable(st.sessions.getValue("s1")))
        st = st.apply(CBoxSessionList(listOf(CBoxSession("s1")), viewerAvailable = true), 0.0)
        assertTrue(st.viewerAvailable(st.sessions.getValue("s1")))
        st = st.upsert(CBoxSession("s1", viewerAvailable = false))
        assertFalse(st.viewerAvailable(st.sessions.getValue("s1")))
        // A later reply without the field changes nothing.
        st = st.upsert(CBoxSession("s1"))
        assertFalse(st.viewerAvailable(st.sessions.getValue("s1")))
        assertFalse(st.viewerTopLevel(null).viewerAvailable)
        // Health says the listener is back: the session still cached with `false` doesn't override it.
        st = st.upsert(CBoxSession("s1", viewerAvailable = false)).viewerTopLevel(true)
        assertEquals(false, st.sessions.getValue("s1").viewerAvailable)
        assertTrue(st.viewerAvailable(st.sessions.getValue("s1")))
        // A list whose top level is silent uses its sessions' (live) value.
        st = st.apply(CBoxSessionList(listOf(CBoxSession("s1", viewerAvailable = false))), 0.0)
        assertFalse(st.viewerAvailable(st.sessions.getValue("s1")))
        assertFalse(st.viewerDown().viewerTopLevel(null).viewerAvailable)
    }

    @Test
    fun closingCountsAsLiveButCantBeStoppedAgain() {
        val st = CBoxStore(liveLimit = 1).upsert(CBoxSession("s1", state = CBoxState.Closing))
        assertEquals(1, st.liveCount)
        assertFalse(st.canCreate)
        assertFalse(CBoxState.Closing.canStop)
        assertTrue(CBoxState.Waiting.canStop)
        assertTrue(CBoxSession("s", state = CBoxState.Waiting).promptOpen)
        assertTrue(CBoxSession("s", state = CBoxState.Idle, prompt = CBoxPrompt()).promptOpen)
        assertFalse(CBoxSession("s", state = CBoxState.Idle).promptOpen)
    }

    @Test
    fun treeSplitPutsEarlierTurnsOnTopOnlyWhileOlderMessagesExist() {
        val nodes = listOf(CBoxNode("old", turn = "gone"), CBoxNode("kid", parent = "old"), CBoxNode("loose"),
            CBoxNode("here", turn = "m1"))
        val (earlier, orphans) = CBoxTreeLayout.split(nodes, setOf("m1"), hasMore = true)
        assertEquals(listOf("old", "kid"), earlier.map { it.id })
        assertEquals(listOf("loose"), orphans.map { it.id })
        val (none, all) = CBoxTreeLayout.split(nodes, setOf("m1"), hasMore = false)
        assertTrue(none.isEmpty())
        assertEquals(listOf("old", "kid", "loose"), all.map { it.id })
    }

    // ---- fix round 2: stale REST data ----

    private fun user(id: String, seq: Int, cid: String, d: CBoxMessage.Delivery?) =
        CBoxMessage(id, seq, CBoxMessage.Role.User, "hi", created = seq.toDouble(), clientId = cid, delivery = d)

    @Test
    fun aDelayedClose202CantOverwriteTheStreamsFinalStopped() {
        var st = CBoxStore().upsert(CBoxSession("s1", state = CBoxState.Idle)).beginAction(1, "s1")
        st = st.feed("e1", CBoxEvent.Status("s1", CBoxState.Closing, null, null)).store
        st = st.feed("e2", CBoxEvent.Session(CBoxSession("s1", state = CBoxState.Stopped))).store
        st = st.finishAction(1, CBoxSession("s1", state = CBoxState.Closing))
        assertEquals(CBoxState.Stopped, st.sessions.getValue("s1").state)
        assertFalse(st.isActing(1))
        // A reply with no stream event meanwhile is applied as is.
        st = st.beginAction(2, "s1").finishAction(2, CBoxSession("s1", state = CBoxState.Starting))
        assertEquals(CBoxState.Starting, st.sessions.getValue("s1").state)
    }


    @Test
    fun aResetDropsActionRepliesInFlightExceptANewSession() {
        var st = CBoxStore().upsert(CBoxSession("s1", state = CBoxState.Idle)).beginAction(1, "s1").beginAction(2, null)
        st = st.feed("r", CBoxEvent.Reset).store
        st = st.finishAction(1, CBoxSession("s1", state = CBoxState.Closing))
        assertEquals(CBoxState.Idle, st.sessions.getValue("s1").state)
        st = st.finishAction(2, CBoxSession("s9", state = CBoxState.Starting))
        assertEquals("a create's tab can still open", CBoxState.Starting, st.sessions.getValue("s9").state)
    }

    @Test
    fun anOlderEpochNeverOverwritesANewerOne() {
        var st = CBoxStore().feed("e1", CBoxEvent.Session(CBoxSession("s1", state = CBoxState.Starting, epoch = 3))).store
        st = st.upsert(CBoxSession("s1", state = CBoxState.Closing, epoch = 2))
        assertEquals(CBoxState.Starting, st.sessions.getValue("s1").state)
        st = st.apply(CBoxSessionList(listOf(CBoxSession("s1", state = CBoxState.Stopped, epoch = 2))), 0.0)
        assertEquals(CBoxState.Starting, st.sessions.getValue("s1").state)
        st = st.apply(CBoxSnapshot(CBoxSession("s1", state = CBoxState.Stopped, epoch = 1), listOf(msg("m", 1))), 0.0)
        assertEquals(CBoxState.Starting, st.sessions.getValue("s1").state)
        assertEquals("the snapshot's messages still land", listOf("m"), st.messages("s1").map { it.id })
        // Same or newer epoch applies; a payload without one applies too (an agent that doesn't send it).
        st = st.upsert(CBoxSession("s1", state = CBoxState.Idle, epoch = 3))
        assertEquals(CBoxState.Idle, st.sessions.getValue("s1").state)
        st = st.upsert(CBoxSession("s1", state = CBoxState.Working))
        assertEquals(CBoxState.Working, st.sessions.getValue("s1").state)
        assertEquals(3L, st.epochs["s1"])
        // A reset: the PC may have restarted its epochs.
        st = st.invalidateAll().upsert(CBoxSession("s1", state = CBoxState.Idle, epoch = 1))
        assertEquals(CBoxState.Idle, st.sessions.getValue("s1").state)
    }

    @Test
    fun anOlderPageAfterAResetOrANewSnapshotIsDropped() {
        val snap = CBoxSnapshot(CBoxSession("s1"), listOf(msg("m5", 5), msg("m6", 6)), hasMore = true)
        var st = CBoxStore().beginFetch("s1", 1).finishSnapshot(snap, 1, 0.0).beginPage("s1", 2)
        val reset = st.feed("r", CBoxEvent.Reset).store
        assertEquals(listOf("m5", "m6"), reset.finishOlder("s1", 2, listOf(msg("m1", 1)), false).messages("s1").map { it.id })
        assertTrue("stale has_more not restored", reset.finishOlder("s1", 2, listOf(msg("m1", 1)), false).hasMore("s1"))
        // A new snapshot landed while the page was out: the page may not join up with it.
        val resnap = st.beginFetch("s1", 3).finishSnapshot(snap.copy(messages = listOf(msg("m9", 9))), 3, 0.0)
        assertFalse("m1" in resnap.finishOlder("s1", 2, listOf(msg("m1", 1)), false).messages("s1").map { it.id })
        // The current page applies.
        st = st.finishOlder("s1", 2, listOf(msg("m4", 4)), false)
        assertEquals(listOf("m4", "m5", "m6"), st.messages("s1").map { it.id })
        assertFalse(st.hasMore("s1"))
        assertTrue(st.pages.isEmpty())
    }

    @Test
    fun aPendingCopyNeverDowngradesADeliveredOne() {
        var st = CBoxStore().upsert(CBoxSession("s1")).echo("hi", "s1", 0.0, "c1")
        st = st.feed("e1", CBoxEvent.Message("s1", user("client-c1", 2, "c1", CBoxMessage.Delivery.Delivered))).store
        st = st.beginAction(1, "s1").finishAction(1, CBoxSession("s1"), user("client-c1", 2, "c1", CBoxMessage.Delivery.Pending))
        assertEquals(listOf(CBoxMessage.Delivery.Delivered), st.messages("s1").map { it.delivery })
        // The transcript's own row (client_id, no delivery field) counts as confirmed too.
        st = st.feed("e2", CBoxEvent.Message("s1", user("t-7", 2, "c1", null))).store
        st = st.upsert(user("client-c1", 3, "c1", CBoxMessage.Delivery.Pending), "s1")
        assertEquals(listOf("t-7"), st.messages("s1").map { it.id })
        // failed → pending (a retry) is allowed, and so is pending → failed.
        st = st.upsert(user("client-c2", 4, "c2", CBoxMessage.Delivery.Failed), "s1")
            .upsert(user("client-c2", 4, "c2", CBoxMessage.Delivery.Pending), "s1")
        assertEquals(CBoxMessage.Delivery.Pending, st.messages("s1").last().delivery)
    }

    @Test
    fun aMessageThePcLostTurnsFailedWithRetryInsteadOfVanishing() {
        var st = CBoxStore().upsert(CBoxSession("s1"))
            .upsert(user("client-c1", 3, "c1", CBoxMessage.Delivery.Pending), "s1")
            .upsert(user("client-c2", 4, "c2", CBoxMessage.Delivery.Delivered), "s1")
        st = st.beginFetch("s1", 1).finishSnapshot(CBoxSnapshot(CBoxSession("s1"), listOf(msg("m1", 1))), 1, 0.0)
        val lost = st.messages("s1").single { it.clientId == "c1" }
        assertTrue(lost.isLocal)
        assertTrue(lost.isFailed)
        assertEquals(CBoxStore.LOST, lost.error)
        assertTrue("a delivered copy that aged out isn't flagged", st.messages("s1").none { it.clientId == "c2" })
    }

    @Test
    fun aSendReplyLandingDuringASnapshotIsReplayedNotLost() {
        // The snapshot was taken before the message was queued; the send reply lands first.
        var st = CBoxStore().upsert(CBoxSession("s1")).echo("hi", "s1", 0.0, "c1").beginFetch("s1", 1).beginAction(2, "s1")
        st = st.finishAction(2, CBoxSession("s1", state = CBoxState.Working), user("client-c1", 2, "c1", CBoxMessage.Delivery.Pending))
        st = st.finishSnapshot(CBoxSnapshot(CBoxSession("s1", state = CBoxState.Idle), listOf(msg("m1", 1))), 1, 0.0)
        val m = st.messages("s1").single { it.clientId == "c1" }
        assertEquals("client-c1", m.id)
        assertTrue(m.isPending)
        assertEquals(CBoxState.Working, st.sessions.getValue("s1").state)
    }

    @Test
    fun aCloseReplyMergedIntoAnInFlightSnapshotKeepsTheStreamsStopped() {
        var st = CBoxStore().upsert(CBoxSession("s1", state = CBoxState.Idle)).beginFetch("s1", 1).beginAction(2, "s1")
        st = st.feed("e1", CBoxEvent.Session(CBoxSession("s1", state = CBoxState.Stopped))).store
        st = st.finishAction(2, CBoxSession("s1", state = CBoxState.Closing))
        st = st.finishSnapshot(CBoxSnapshot(CBoxSession("s1", state = CBoxState.Closing)), 1, 0.0)
        assertEquals(CBoxState.Stopped, st.sessions.getValue("s1").state)
    }

    /** Round-3 P2: a status event carries the epoch and a stale one (delayed, replayed) is dropped. */
    @Test
    fun statusEventsAreOrderedByTheirEpoch() {
        var st = CBoxStore().upsert(CBoxSession("s1", state = CBoxState.Working, epoch = 200))
        val p = CBoxPrompt(title = "Run?", revision = 5L)
        st = st.feed("1", CBoxEvent.Status("s1", CBoxState.Waiting, null, p, epoch = 300)).store
        assertEquals(CBoxState.Waiting, st.sessions.getValue("s1").state)
        // An older status (it raced the newer one) can't undo the prompt.
        st = st.feed("2", CBoxEvent.Status("s1", CBoxState.Working, "✻ old", null, epoch = 250)).store
        assertEquals(CBoxState.Waiting, st.sessions.getValue("s1").state)
        assertEquals(p, st.sessions.getValue("s1").prompt)
        // Nor can an older REST copy.
        st = st.upsert(CBoxSession("s1", state = CBoxState.Idle, epoch = 260))
        assertEquals(CBoxState.Waiting, st.sessions.getValue("s1").state)
        st = st.feed("3", CBoxEvent.Status("s1", CBoxState.Working, "✻ new", null, epoch = 310)).store
        assertEquals(CBoxState.Working, st.sessions.getValue("s1").state)
        assertEquals(310L, st.sessions.getValue("s1").epoch)
        // An agent without status epochs still applies.
        st = st.feed("4", CBoxEvent.Status("s1", CBoxState.Idle, null, null)).store
        assertEquals(CBoxState.Idle, st.sessions.getValue("s1").state)
    }

    /** Round 4 (Codex): a delayed session payload never overwrites newer viewer health, from health or another session. */
    @Test
    fun aDelayedSessionPayloadNeverOverwritesNewerViewerHealth() {
        var st = CBoxStore().upsert(CBoxSession("s1", epoch = 10, viewerAvailable = false))
            .upsert(CBoxSession("s2", epoch = 20, viewerAvailable = true))
        assertTrue(st.viewerAvailable)
        st = st.upsert(CBoxSession("s1", epoch = 11, viewerAvailable = false))
        assertTrue("an older report (another session's payload) loses", st.viewerAvailable)
        st = st.upsert(CBoxSession("s1", epoch = 21, viewerAvailable = false))
        assertFalse("a newer one wins", st.viewerAvailable)
        st = st.viewerTopLevel(true)
        st = st.upsert(CBoxSession("s2", epoch = 21, viewerAvailable = false))
        assertTrue("health is newer than every payload known when it came", st.viewerAvailable)
        st = st.apply(CBoxSnapshot(CBoxSession("s1", epoch = 21, viewerAvailable = false)), 0.0)
        assertTrue(st.viewerAvailable)
        st = st.upsert(CBoxSession("s1", epoch = 30, viewerAvailable = false))
        assertFalse("a payload newer than the health report wins", st.viewerAvailable)
    }

    /** Round-3 P3: viewer health is independent of status updates (a cached session flag never comes back). */
    @Test
    fun aStatusEventNeverChangesViewerHealth() {
        var st = CBoxStore().upsert(CBoxSession("s1", viewerAvailable = false)).viewerTopLevel(true)
        assertTrue(st.viewerAvailable(st.sessions.getValue("s1")))
        st = st.feed("1", CBoxEvent.Status("s1", CBoxState.Working, "✻", null)).store
        assertTrue(st.viewerAvailable(st.sessions.getValue("s1")))
    }
}
