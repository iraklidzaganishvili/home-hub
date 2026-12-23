package com.ikohub.claude

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

internal fun fixture(name: String): String =
    requireNotNull(CBoxWireTest::class.java.getResource("/cbox/$name")) { "missing fixture $name" }.readText()

class CBoxWireTest {
    @Test
    fun sessionListDecodesLenientlyAndSkipsBadRows() {
        val list = CBoxJson.sessionList(fixture("sessions.json"))
        assertEquals(3, list.sessions.size)
        assertEquals(listOf("/home/user", "/home/user/web-app", "/home/user/home-hub"), list.cwds)
        assertEquals(6, list.liveLimit)
        assertEquals(1763760200.25, list.now, 0.0001)

        val first = list.sessions[0]
        assertEquals("fix grades", first.title)
        assertEquals(CBoxState.Working, first.state)
        assertEquals(1763760100.0, first.lastActive, 0.0)
        assertEquals(2, first.agentsRunning)
        assertTrue(first.window)
        assertEquals("✻ Cogitating… (12s · ↓ 3.4k tokens)", first.activity)
        assertNull(first.prompt)

        val second = list.sessions[1]
        assertEquals(listOf("22222222-bbbb-4bbb-8bbb-000000000002"), second.sids)
        assertEquals(CBoxState.Waiting, second.state)
        val p = second.prompt!!
        assertEquals(CBoxPrompt.Kind.Permission, p.kind)
        assertEquals("Apply the fix?", p.title)
        assertEquals(listOf("1", "2", "3"), p.options.map { it.key })
        assertEquals("Yes, don't ask", p.options[1].label)
        assertEquals("user", second.displayTitle)

        val future = list.sessions[2]
        assertEquals(CBoxState.Idle, future.state)
        assertEquals(future.id, future.sid)
        assertEquals(future.created, future.lastActive, 0.0)
    }

    @Test
    fun snapshotDecodesMessagesTreeAndNumericCursor() {
        val snap = CBoxJson.snapshot(fixture("snapshot.json"))
        assertEquals("1234", snap.cursor)
        assertEquals(1763760100.0, snap.now, 0.0)
        assertEquals(2, snap.messages.size)
        val asst = snap.messages.first { it.id == "m-asst-1" }
        assertEquals(CBoxMessage.Status.Streaming, asst.status)
        assertEquals(listOf("📖 reading GradesView.swift"), asst.activity)
        assertEquals("claude-opus-4-7", asst.model)
        assertNull(asst.error)
        assertTrue(snap.messages.first { it.id == "m-user-1" }.isUser)

        val (a1, job) = snap.tree
        assertNull(a1.parent)
        assertEquals("coder", a1.type)
        assertEquals(48200, a1.tokens)
        assertEquals("m-asst-1", a1.turn)
        assertTrue(a1.isRunning)
        assertEquals("a1", job.parent)
        assertEquals(CBoxNode.AI.Codex, job.ai)
        assertEquals(1763760052.0, job.ended!!, 0.0)
        assertEquals("DONE", job.badge)
        assertNull(job.tokens)
    }

    @Test
    fun unknownEnumValuesDefault() {
        val n = CBoxJson.node(JSONObject("""{"id":7,"ai":"GPT","state":"weird","parent":3}"""))!!
        assertEquals("7", n.id)
        assertEquals("3", n.parent)
        assertEquals(CBoxNode.AI.Claude, n.ai)
        assertEquals(CBoxNode.State.Unknown, n.state) // neutral "?", never Done
        assertEquals("agent", n.type)
        assertEquals(CBoxNode.AI.Agy, CBoxJson.node(JSONObject("""{"id":"x","ai":"AGY"}"""))!!.ai)
        assertNull(CBoxJson.node(JSONObject("""{"label":"no id"}""")))
        val p = CBoxJson.prompt(JSONObject("""{"kind":"new","options":[{"label":"no key"},{"key":"2"}]}"""))
        assertEquals(CBoxPrompt.Kind.Unknown, p.kind)
        assertEquals(listOf(CBoxOption("2", "2")), p.options)
        // pc-agent's `selected` (the terminal's cursor) is kept: an un-numbered menu shows "❯" on it.
        val trust = CBoxJson.prompt(JSONObject("""{"kind":"menu","options":[{"key":"Enter","label":"Yes, proceed","keys":["Enter"],"selected":true},
            {"key":"Escape","label":"No, exit","keys":["Escape"],"selected":false}]}"""))
        assertEquals(listOf(true, false), trust.options.map { it.selected })
        assertEquals(listOf("❯", "·"), trust.options.map { optionBadge(it) })
    }

    @Test
    fun statesGlyphsAndLiveness() {
        assertEquals(listOf("●", "◌", "●", "!", "■", "■"), listOf(CBoxState.Starting, CBoxState.Idle, CBoxState.Working,
            CBoxState.Waiting, CBoxState.Stopped, CBoxState.Archived).map { it.glyph })
        assertEquals(CBoxState.Idle, CBoxState.of("some_future_state"))
        assertTrue(CBoxState.Waiting.isLive)
        assertFalse(CBoxState.Stopped.isLive)
        assertFalse(CBoxState.Archived.isLive)
    }

    @Test
    fun displayTitleFallsBackToTheFolderOnWindowsAndPosix() {
        assertEquals("proj", CBoxSession("a", cwd = "C:\\Users\\User\\proj\\").displayTitle)
        assertEquals("web-app", CBoxSession("a", cwd = "/home/user/web-app").displayTitle)
        assertEquals("Claude", CBoxSession("a").displayTitle)
        assertEquals("named", CBoxSession("a", title = "named", cwd = "/x").displayTitle)
    }

    @Test
    fun bodiesAreSnakeCaseAndSkipEmptyFields() {
        val c = JSONObject(CBoxJson.create("C:\\Users\\User", "opus", "", "hi"))
        assertEquals("C:\\Users\\User", c.getString("cwd"))
        assertEquals("opus", c.getString("model"))
        assertFalse(c.has("effort"))
        assertEquals("hi", c.getString("text"))
        assertEquals("""{"archived":true}""", CBoxJson.patch(archived = true))
        assertEquals("""{"title":"x"}""", CBoxJson.patch(title = "x"))
        assertEquals("""{"keys":["1","Enter"]}""", CBoxJson.keys(listOf("1", "Enter")))
        // A quick key carries the revision of the card it was tapped on (additive; none without a revision).
        val tapped = JSONObject(CBoxJson.keys(listOf("Enter"), 42L))
        assertEquals(setOf("keys", "card_rev"), tapped.keys().asSequence().toSet())
        assertEquals(42L, tapped.getLong("card_rev"))
        assertEquals("Enter", tapped.getJSONArray("keys").getString(0))
        assertEquals("""{"keys":["Enter"]}""", CBoxJson.keys(listOf("Enter"), null))
    }

    @Test
    fun keysOutsideTheAllowlistAreRefused() {
        assertEquals(20, CBOX_KEYS.size)
        for (bad in listOf("rm -rf", "C-d", "0", "", "Enter\n")) {
            try { CBoxJson.keys(listOf(bad)); fail("accepted $bad") } catch (_: IllegalArgumentException) {}
        }
        try { CBoxJson.keys(emptyList()); fail("accepted no keys") } catch (_: IllegalArgumentException) {}
    }

    @Test
    fun eventsDecodeAndBadOnesAreSkipped() {
        val status = CBoxJson.event("status", """{"session_id":"s1","state":"waiting","activity":null,"prompt":{"kind":"menu","title":"Pick","lines":[],"options":[{"key":"1","label":"A"}]}}""")
        assertEquals(CBoxEvent.Status("s1", CBoxState.Waiting, null, CBoxPrompt(CBoxPrompt.Kind.Menu, "Pick", emptyList(), listOf(CBoxOption("1", "A")))), status)
        assertEquals(CBoxEvent.Reset, CBoxJson.event("reset", "{}"))
        assertEquals(CBoxEvent.Reset, CBoxJson.event("reset", ""))
        assertNull(CBoxJson.event("mystery", """{"x":1}"""))
        assertNull(CBoxJson.event("message", "not json"))
        assertNull(CBoxJson.event("message", """{"message":{"id":"m"}}"""))
        assertNull(CBoxJson.event("status", """{"session_id":"s1"}"""))
        val tree = CBoxJson.event("tree", """{"sessionId":"s1","nodes":[{"id":"n1"},{"bad":1}],"now":20}""") as CBoxEvent.Tree
        assertEquals(listOf("n1"), tree.nodes.map { it.id })
        assertEquals(20.0, tree.now, 0.0)
    }

    @Test
    fun errorCodesBecomePlainWords() {
        assertEquals("Too many live Claude sessions. Close one first.", cboxError(409, """{"error":"too_many"}"""))
        assertEquals("Message too long (64 KiB max).", cboxError(413, null))
        assertEquals("That folder isn't in the allowed list.", cboxError(400, """{"error":"bad_cwd"}"""))
        assertEquals("Claude is logged out on the PC.", cboxError(503, """{"error":"logged_out"}"""))
        assertNull(cboxError(500, """{"error":"other"}"""))
        assertEquals("Access denied. Check the API token.", CBoxHttp.errorText(401, null))
    }

    // ---- fix round 1 contract ----

    @Test
    fun fix1SnapshotDecodesRevisionOptionIdsDeliveryPagingAndViewer() {
        val snap = CBoxJson.snapshot(fixture("snapshot-fix1.json"))
        assertEquals(true, snap.hasMore)
        assertEquals(false, snap.viewerAvailable)
        assertEquals(true, snap.session.viewerAvailable)
        assertTrue(snap.session.promptOpen)
        val p = snap.session.prompt!!
        assertEquals(12L, p.revision)
        assertEquals(listOf("yes", "always", "opt-2"), p.options.map { it.id })
        assertEquals(listOf("1", "2", "Down"), p.options.map { it.key })
        assertEquals("keys outside the allowlist are dropped", listOf("Down", "Down", "Enter"), p.options[2].keys)
        val (u1, u2, a1) = snap.messages
        assertEquals("0b7f6a1e-2c55-4d7e-9a43-6f0d7c1f1a01", u1.clientId)
        assertEquals(CBoxMessage.Delivery.Delivered, u1.delivery)
        assertEquals(CBoxMessage.Delivery.Failed, u2.delivery)
        assertEquals("paste failed", u2.error)
        assertTrue(u2.isFailed)
        assertNull("unknown delivery values decode as none", a1.delivery)
        assertNull(a1.clientId)
    }

    @Test
    fun fix1OldPayloadsStillDecode() {
        val snap = CBoxJson.snapshot(fixture("snapshot.json"))
        assertNull(snap.hasMore)
        assertNull(snap.session.viewerAvailable)
        val p = CBoxJson.prompt(JSONObject("""{"kind":"menu","options":[{"key":"1","label":"A"}]}"""))
        assertNull(p.revision)
        assertEquals("1", p.options.single().id)
        assertEquals(listOf("1"), p.options.single().keys)
    }

    @Test
    fun closingStateAndCloseReplies() {
        assertEquals(CBoxState.Closing, CBoxState.of("closing"))
        assertEquals(CBoxState.Closing, CBoxJson.sessionBoxOrNull("""{"session":{"id":"s","state":"closing"}}""")?.state)
        assertNull(CBoxJson.sessionBoxOrNull(""))
        assertNull(CBoxJson.sessionBoxOrNull("""{"state":"closing"}"""))
        assertEquals(true, CBoxJson.viewerAvailable("""{"ok":true,"viewer_available":true}"""))
        assertNull(CBoxJson.viewerAvailable("""{"ok":true}"""))
        assertNull(CBoxJson.viewerAvailable("not json"))
    }

    @Test
    fun fix1BodiesCarryClientIdAndPromptChoice() {
        val send = JSONObject(CBoxJson.send("hi", "c-1"))
        assertEquals("hi", send.getString("text"))
        assertEquals("c-1", send.getString("client_id"))
        assertFalse(JSONObject(CBoxJson.send("hi")).has("client_id"))
        val create = JSONObject(CBoxJson.create("C:\\x", "opus", "low", "go", "c-2"))
        assertEquals("c-2", create.getString("client_id"))
        val empty = JSONObject(CBoxJson.create("C:\\x", null, null, null, "c-3"))
        assertEquals("an empty create carries its client_id too", "c-3", empty.getString("client_id"))
        assertFalse(empty.has("text"))
        val choice = JSONObject(CBoxJson.promptChoice(12L, "always"))
        assertEquals(12L, choice.getLong("revision"))
        assertEquals("always", choice.getString("option_id"))
        assertEquals(setOf("revision", "option_id"), choice.keys().asSequence().toSet())
    }

    @Test
    fun fix1ErrorCodes() {
        assertEquals("prompt_open", cboxErrorCode("""{"error":"prompt_open"}"""))
        assertEquals("", cboxErrorCode("oops"))
        assertEquals("Answer Claude's question first.", cboxError(409, """{"error":"prompt_open"}"""))
        assertEquals("The question changed. Check the new one.", cboxError(409, """{"error":"stale_prompt"}"""))
        assertEquals("Couldn't stop Claude on the PC. Try again.", cboxError(500, """{"error":"close_failed"}"""))
        val e = CBoxHttpException(409, "stale_prompt", "x")
        assertEquals(409, e.code)
        assertTrue(e is java.io.IOException)
    }

    @Test
    fun fix2SessionFieldsCloseErrorAndEpoch() {
        val s = CBoxJson.sessionBox("""{"session":{"id":"a","state":"closing","close_error":"kill failed: access denied","epoch":7}}""")
        assertEquals(CBoxState.Closing, s.state)
        assertEquals("kill failed: access denied", s.closeError)
        assertEquals(7L, s.epoch)
        assertTrue(s.canRetryClose)
        // Only the older `error: close_failed` field, or the `close_failed` state: still a reason, still retryable.
        val old = CBoxJson.sessionBox("""{"session":{"id":"a","state":"closing","error":"close_failed"}}""")
        assertEquals("Couldn't stop Claude on the PC. Try again.", old.closeError)
        val st = CBoxJson.sessionBox("""{"session":{"id":"a","state":"close_failed"}}""")
        assertEquals(CBoxState.Closing, st.state)
        assertTrue(st.canRetryClose)
        // Not closing: an old close_error doesn't offer a retry; a null one is no error.
        assertFalse(CBoxJson.sessionBox("""{"session":{"id":"a","state":"stopped","close_error":"x"}}""").canRetryClose)
        assertNull(CBoxJson.sessionBox("""{"session":{"id":"a","state":"closing","close_error":null}}""").closeError)
        // The reply's top-level epoch fills a session without its own; the session's own wins.
        assertEquals(9L, CBoxJson.sessionBox("""{"session":{"id":"a"},"epoch":9}""").epoch)
        assertEquals(3L, CBoxJson.sessionBox("""{"session":{"id":"a","epoch":3},"epoch":9}""").epoch)
        assertEquals(4L, CBoxJson.sessionBoxOrNull("""{"session":{"id":"a","state":"closing"},"epoch":4}""")!!.epoch)
        assertEquals(5L, CBoxJson.snapshot("""{"session":{"id":"a"},"messages":[],"epoch":5}""").session.epoch)
        assertNull(CBoxJson.sessionBox("""{"session":{"id":"a"}}""").epoch)
    }

    @Test
    fun sendAndCreateRepliesCarryThePcCopyOfTheMessage() {
        val r = CBoxJson.reply("""{"session":{"id":"a","state":"working"},
            "message":{"id":"client-c1","seq":4,"role":"user","text":"hi","client_id":"c1","delivery":"failed","error":"start_timeout"}}""")
        assertEquals("a", r.session.id)
        val m = r.message!!
        assertEquals("c1", m.clientId)
        assertEquals(CBoxMessage.Delivery.Failed, m.delivery)
        assertEquals("start_timeout", m.error)
        assertNull(CBoxJson.reply("""{"session":{"id":"a"},"message":null}""").message)
        assertNull(CBoxJson.reply("""{"session":{"id":"a"}}""").message)
    }

    /** Round 4: a pending message says why it waits; the new refusals read as words. */
    @Test
    fun holdAndRound4Codes() {
        val m = CBoxJson.reply("""{"session":{"id":"a"},"message":{"id":"client-c1","seq":4,"role":"user","text":"hi",
            "client_id":"c1","delivery":"pending","hold":"unsent_above"}}""").message!!
        assertEquals("unsent_above", m.hold)
        assertNull(CBoxJson.reply("""{"session":{"id":"a"},"message":{"id":"x","seq":1,"role":"user","text":"hi"}}""").message!!.hold)
        assertEquals("That question doesn't fit on the phone. Answer it with the number keys on its card.", cboxError(409, """{"error":"prompt_clipped"}"""))
        assertEquals("Claude's screen isn't clear right now. Check its card in the chat and try again.", cboxError(409, """{"error":"screen_unclear"}"""))
    }

    @Test
    fun fix2ErrorCodes() {
        assertEquals("The PC can't read its Claude session list right now.", cboxError(503, """{"error":"registry_blocked"}"""))
        assertEquals("The PC can't read its Claude session list right now.", cboxError(503, """{"error":"registry_unavailable"}"""))
        assertEquals("Open on PC isn't available right now.", cboxError(409, """{"error":"viewer_unavailable"}"""))
        assertEquals("The PC couldn't save that change. Try again.", cboxError(500, """{"error":"save_failed"}"""))
        assertTrue(CBoxHttpException(503, "registry_blocked", "x").isRegistryBlocked)
        assertTrue(CBoxHttpException(503, "registry_unavailable", "x").isRegistryBlocked)
        assertFalse(CBoxHttpException(503, "unavailable", "x").isRegistryBlocked)
        // The health route's flag.
        assertEquals(true, CBoxJson.viewerAvailable("""{"ok":true,"viewer_available":true}"""))
        assertNull(CBoxJson.viewerAvailable("""{"ok":true}"""))
    }

    /** Round-3: revisions are millisecond-based Longs; the prompt carries its body and clipped flag; status
     *  events keep their epoch. */
    @Test
    fun promptBodyLongRevisionAndStatusEpochDecode() {
        val p = CBoxJson.prompt(org.json.JSONObject("""{"kind":"permission","title":"Do you want to proceed?","revision":95312215211,
            "body":[" Bash command"," cat <<EOF"," Tip: rm"," EOF"," Do you want to proceed?"],"clipped":true,"options":[]}"""))
        assertEquals(95312215211L, p.revision)
        assertEquals(5, p.body.size)
        assertTrue(p.clipped)
        assertEquals(95312215211L, org.json.JSONObject(CBoxJson.promptChoice(95312215211L, "1")).getLong("revision"))
        val old = CBoxJson.prompt(org.json.JSONObject("""{"kind":"menu","title":"x","options":[]}"""))
        assertTrue(old.body.isEmpty() && !old.clipped)
        assertTrue("1.8.2 agent: no full_body", p.fullBody.isEmpty() && old.fullBody.isEmpty())
        val full = CBoxJson.prompt(org.json.JSONObject("""{"kind":"permission","title":"t","body":["a","b"],"clipped":true,
            "full_body":["a","b","c","d"],"options":[]}"""))
        assertEquals(listOf("a", "b", "c", "d"), full.fullBody)
        val ev = CBoxJson.event("status", """{"session_id":"s1","state":"waiting","epoch":1795291200123}""")
        assertEquals(1795291200123L, (ev as CBoxEvent.Status).epoch)
    }

    /** 1.9.0 computer sessions: a 1.8.2 payload (no source/attach) is a phone session that can do everything. */
    @Test
    fun oldPayloadWithoutSourceIsAPhoneSession() {
        val s = CBoxJson.session(JSONObject("""{"id":"a1b2","title":"fix grades","cwd":"C:\\Users\\User\\proj",
            "state":"working","created":1763760000,"lastActive":1763760100}"""))!!
        assertEquals(CBoxSource.Phone, s.source)
        assertFalse(s.isComputer)
        assertEquals(CBoxAttach.Ok, s.attach)
        assertFalse(s.attachReadOnly)
        assertEquals("C:\\Users\\User\\proj", s.cwd)
    }

    /** 1.23.0: `can_end` and `tab_color` of a PC chat; absent or odd = not offered, no colour. */
    @Test
    fun computerSessionDecodesCanEndAndTabColor() {
        fun of(extra: String) = CBoxJson.session(JSONObject("""{"id":"pc-a","source":"computer"$extra}"""))!!
        val s = of(""","can_end":true,"tab_color":"#eb6f92"""" + "")
        assertTrue(s.canEnd)
        assertEquals(0xFFEB6F92L, s.tabColor)
        assertFalse(of("").canEnd)
        for (odd in listOf("null", "\"red\"", "\"#12345\"", "\"#12345g\"", "7")) assertNull(odd, of(""","tab_color":$odd""").tabColor)
    }

    @Test
    fun computerSessionDecodesSourceCwdAndAttach() {
        val s = CBoxJson.session(JSONObject("""{"id":"pc-5f0c1e2a-0000-4000-8000-000000000001","title":"refactor auth",
            "cwd":"C:\\Users\\User\\home-hub","state":"idle","source":"computer","attach":"ok","created":1763760000}"""))!!
        assertEquals(CBoxSource.Computer, s.source)
        assertTrue(s.isComputer)
        assertEquals(CBoxAttach.Ok, s.attach)
        assertFalse(s.attachReadOnly)
        assertEquals("refactor auth", s.displayTitle)
        val ro = CBoxJson.session(JSONObject("""{"id":"pc-x","source":"computer","attach":"read_only","state":"working"}"""))!!
        assertTrue(ro.attachReadOnly)
        // Unknown values degrade safely: an unknown source is a phone session, an unknown attach is reachable.
        val odd = CBoxJson.session(JSONObject("""{"id":"y","source":"tablet","attach":"later"}"""))!!
        assertEquals(CBoxSource.Phone, odd.source)
        assertEquals(CBoxAttach.Ok, odd.attach)
        // attach only matters for computer sessions.
        assertFalse(CBoxJson.session(JSONObject("""{"id":"z","attach":"read_only"}"""))!!.attachReadOnly)
    }

    @Test
    fun aSessionListMixesPhoneAndComputerSessions() {
        val list = CBoxJson.sessionList("""{"sessions":[{"id":"s1","title":"phone one","state":"idle"},
            {"id":"pc-abc","title":"pc one","state":"waiting","source":"computer","cwd":"/home/user/x"}],"cwds":[],"now":10}""")
        assertEquals(listOf(CBoxSource.Phone, CBoxSource.Computer), list.sessions.map { it.source })
        val (phone, pc) = cboxSplitSessions(list.sessions)
        assertEquals(listOf("s1"), phone.map { it.id })
        assertEquals(listOf("pc-abc"), pc.map { it.id })
    }
}
