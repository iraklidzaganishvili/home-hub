package com.ikohub.claude

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** R3: pc-agent's hook-driven `live` (state-design.md C1) decoded and put into words. */
class CBoxLiveTest {
    private val working = """{"id":"pc-1","state":"working","source":"computer","model":"claude-opus-5-5","live":{"v":1,
        "phase":"working","detail":"tool","since":1000.0,"source":"hooks",
        "turn":{"id":"t1","started_at":950.0,"system":false,"tools_done":7},
        "tool":{"name":"Bash","summary":"💻 cargo test -p pc-agent","started_at":1000.0},"tools_running":1,
        "agents":[{"id":"a1","type":"general-purpose","started_at":960.0,"tool":{"name":"Bash","summary":"💻 sleep 10","started_at":970.0}}],
        "agents_running":1,"wait":null,"error":null,"context":{"used":123456,"window":200000,"pct":62},"updated_at":1001.0}}"""

    private fun session(raw: String) = CBoxJson.session(JSONObject(raw))!!
    private fun live(live: String, state: String = "working") = session("""{"id":"c1","state":"$state","live":$live}""")

    @Test fun decodesEveryFieldSnakeCase() {
        val l = session(working).live!!
        assertEquals(CBoxLive.Phase.Working, l.phase)
        assertEquals("tool", l.detail)
        assertEquals(950.0, l.turnStartedAt!!, 0.0)
        assertEquals("Bash", l.tool!!.name)
        assertEquals(1000.0, l.tool!!.startedAt!!, 0.0)
        assertEquals(1, l.toolsRunning)
        assertEquals(1, l.agentsRunning)
        assertEquals("sleep 10", dropGlyph(l.agents.single().tool!!.summary))
        assertEquals(62, l.contextPct)
        assertFalse(l.fromPidFile)
    }

    @Test fun absentNullOrOddLiveNeverCostsTheSession() {
        assertNull(session("""{"id":"c1","state":"idle"}""").live)
        assertNull(session("""{"id":"c1","state":"idle","live":null}""").live)
        assertNull(session("""{"id":"c1","state":"idle","live":"on"}""").live)
        // Unknown phase, wrong types, negative counts: defaults, never a throw.
        val l = live("""{"phase":"queued","tools_running":-3,"agents":[1,{"id":"x"}],"context":{"pct":"lots"},"wait":{"kind":"question","questions":[{"question":""},{"question":"Which DB?","options":["pg","sqlite"]}]}}""").live!!
        assertEquals(CBoxLive.Phase.Unknown, l.phase)
        assertEquals(0, l.toolsRunning)
        assertEquals(1, l.agents.size)
        assertNull(l.contextPct)
        assertEquals(listOf("Which DB?"), l.wait!!.questions.map { it.question })
    }

    @Test fun statusEventCarriesLiveAndTheStoreKeepsIt() {
        val e = CBoxJson.event("status", """{"session_id":"c1","state":"idle","activity":"1 agent running","epoch":5,
            "live":{"phase":"idle","detail":"background","source":"hooks","agents_running":1,"agents":[]}}""") as CBoxEvent.Status
        assertEquals(CBoxLive.Phase.Idle, e.live!!.phase)
        val old = CBoxJson.event("status", """{"session_id":"c1","state":"working","activity":"✻ Thinking…"}""") as CBoxEvent.Status
        assertNull(old.live)
    }

    @Test fun phaseFollowsHooksButNotThePidFile() {
        // Hooks say idle while the old state still says working: hooks win.
        assertEquals(CBoxPhase.Idle, cboxPhase(live("""{"phase":"idle","source":"hooks"}""", state = "working")))
        // pid file only: the wire state rules, as before.
        assertEquals(CBoxPhase.Working, cboxPhase(live("""{"phase":"idle","source":"pidfile"}""", state = "working")))
        // Lifecycle states always come from the wire.
        assertEquals(CBoxPhase.Closing, cboxPhase(live("""{"phase":"working"}""", state = "closing")))
        assertEquals(CBoxPhase.Idle, cboxPhase(session("""{"id":"c1","state":"idle"}""")))
    }

    @Test fun stripRunsTheToolWithItsOwnClockAndContext() {
        val t = stripText(session(working), turnSeconds = 300.0, agents = 1, staleFor = null, serverNow = 1072.0)
        assertEquals("Running cargo test -p pc-agent", t.label)
        assertEquals("1m 12s", t.time)
        assertEquals("Opus 5.5 · ctx 62% · 1 agent ›", t.meta)
        assertNull(t.tokens)
    }

    @Test fun stripThinkingCompactingWaitingIdle() {
        val thinking = live("""{"phase":"working","detail":"thinking","turn":{"started_at":100.0}}""")
        assertEquals(StripText("Thinking", "12s", "", null), stripText(thinking, null, 0, null, serverNow = 112.0))
        val compacting = live("""{"phase":"working","detail":"compacting","since":100.0}""")
        assertEquals("Compacting…", stripText(compacting, null, 0, null, 130.0).label)
        val waiting = live("""{"phase":"waiting","detail":"question","wait":{"kind":"question","questions":[{"question":"Which DB?"}]}}""", state = "working")
        assertEquals("Waiting: question", stripText(waiting, null, 0, null, 130.0).label)
        assertTrue(cboxStripVisible(waiting)) // no card docked yet
        val idle = live("""{"phase":"idle","detail":"background","agents_running":1}""", state = "idle")
        assertEquals("In background · 1 agent running", stripText(idle, null, 1, null, 130.0).label)
        assertTrue(cboxStripVisible(idle))
        assertTrue(cboxInBackground(idle))
        // 12-06: background shells alone keep the strip (and the green ring) too.
        val shells = live("""{"phase":"idle","detail":"background","tasks":[{"id":"b1","type":"shell"},{"id":"m1","type":"monitor"}],"tasks_running":2}""", state = "idle")
        assertEquals("In background · 1 shell · 1 monitor running", stripText(shells, null, 0, null, 130.0).label)
        assertTrue(cboxStripVisible(shells) && cboxInBackground(shells))
        assertFalse(cboxStripVisible(live("""{"phase":"idle"}""", state = "idle")))
        assertFalse(cboxInBackground(live("""{"phase":"idle"}""", state = "idle")))
    }

    @Test fun staleLinkStillWins() {
        assertEquals("Connection lost · reconnecting", stripText(session(working), null, 0, staleFor = 3.0, serverNow = 2000.0).label)
        assertNull(stripText(session(working), null, 0, staleFor = 3.0, serverNow = 2000.0).time)
    }

    @Test fun pidFileFallsBackToTheSpinnerAndKeepsContext() {
        val s = session("""{"id":"pc-2","state":"working","source":"computer","activity":null,
            "live":{"phase":"working","source":"pidfile","context":{"pct":40}}}""")
        val t = stripText(s, turnSeconds = 65.0, agents = 0, staleFor = null, serverNow = 99.0)
        assertEquals("Working", t.label)
        assertEquals("1m 5s", t.time)
        assertEquals("ctx 40%", t.meta)
        assertEquals("Working", sessionRowLine(s, 99.0))
    }

    @Test fun theDimmedSendKeySaysWhy() {
        assertNull(composerFilesReason(listOf(CBoxDraftFile("k", "a.png", id = "a.png"))))
        assertEquals("1 file failed — Retry or remove it", composerFilesReason(listOf(CBoxDraftFile("k", "a.png", error = "upload failed"))))
        assertEquals("Waiting for 2 uploads…", composerFilesReason(listOf(CBoxDraftFile("k", "a"), CBoxDraftFile("j", "b"))))
    }

    @Test fun rowLinesForPhoneAndPcChats() {
        assertEquals("Running cargo test -p pc-agent · 5s", sessionRowLine(session(working), 1005.0))
        assertEquals("Which DB?", sessionRowLine(live("""{"phase":"waiting","wait":{"kind":"question","questions":[{"question":"Which DB?"}]}}""")))
        assertEquals("Waiting: permission", sessionRowLine(live("""{"phase":"waiting","wait":{"kind":"permission"}}""")))
        assertEquals("In background · 2 agents running", sessionRowLine(live("""{"phase":"idle","agents_running":2}""", state = "idle")))
        assertEquals("Stopped: rate limit", sessionRowLine(live("""{"phase":"idle","error":{"kind":"rate_limit","at":1.0}}""", state = "idle")))
        assertNull(sessionRowLine(live("""{"phase":"idle"}""", state = "idle")))
        assertEquals("Reading main.rs", sessionRowLine(live("""{"phase":"working","tool":{"name":"Read","summary":"📖 reading main.rs"}}""")))
    }
}
