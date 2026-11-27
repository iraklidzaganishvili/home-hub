package com.ikohub.claude

import com.ikohub.HubConfig
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** K9 (1.6.4): ⋮ → End session client call + the `input_raced` decoder. */
class CBoxEndSessionTest {
    private val archived = """{"session": {"id": "s-1", "state": "archived", "window": false, "archived_at": 5.0, "epoch": 9}}"""

    @Test fun endPostsTheEndActionOfThatSession() {
        val api = CBoxHttp(HubConfig("http://100.64.0.10:8790", "http://100.64.0.20:8791", "test-token"))
        val r = api.endRequest("a/b")
        assertEquals("POST", r.method)
        assertEquals(listOf("api", "cbox", "sessions", "a_b", "end"), r.url.pathSegments)
        assertEquals("Bearer test-token", r.header("Authorization"))
        val body = okio.Buffer().also { r.body!!.writeTo(it) }.readUtf8()
        assertEquals("{}", body)
    }

    @Test fun commandsGetsTheSlashListOfThatSessionWithTheBearer() {
        val api = CBoxHttp(HubConfig("http://100.64.0.10:8790", "http://100.64.0.20:8791", "test-token"))
        val r = api.commandsRequest("a/b", fresh = false)
        assertEquals("GET", r.method)
        assertEquals("100.64.0.20", r.url.host)
        assertEquals(listOf("api", "cbox", "sessions", "a_b", "commands"), r.url.pathSegments)
        assertNull(r.url.queryParameter("fresh"))
        assertEquals("Bearer test-token", r.header("Authorization"))
        assertEquals("1", api.commandsRequest("s1", fresh = true).url.queryParameter("fresh"))
    }

    @Test fun readsOfOneSessionAskForComputerSessionsToo() {
        val api = CBoxHttp(HubConfig("http://100.64.0.10:8790", "http://100.64.0.20:8791", "test-token"))
        assertEquals("1", api.commandsRequest("pc-x", fresh = false).url.queryParameter("computer"))
        assertEquals("1", api.commandsRequest("pc-x", fresh = true).url.queryParameter("computer"))
        val snap = api.sessionRequest("pc-x", before = 7, limit = 50)
        assertEquals("GET", snap.method)
        assertEquals(listOf("api", "cbox", "sessions", "pc-x"), snap.url.pathSegments)
        assertEquals("1", snap.url.queryParameter("computer"))
        assertEquals("7", snap.url.queryParameter("before"))
        assertEquals("50", snap.url.queryParameter("limit"))
        val plain = api.sessionRequest("s1", before = null, limit = null)
        assertEquals("1", plain.url.queryParameter("computer"))
        assertNull(plain.url.queryParameter("before"))
        assertEquals("Bearer test-token", plain.header("Authorization"))
    }

    @Test fun theLiveListAndTheEventStreamAskForComputerSessions() {
        val api = CBoxHttp(HubConfig("http://100.64.0.10:8790", "http://100.64.0.20:8791", "test-token"))
        val live = api.sessionsRequest(archived = false)
        assertEquals(listOf("api", "cbox", "sessions"), live.url.pathSegments)
        assertEquals("1", live.url.queryParameter("computer"))
        assertNull(live.url.queryParameter("archived"))
        val history = api.sessionsRequest(archived = true)
        assertEquals("1", history.url.queryParameter("archived"))
        assertNull(history.url.queryParameter("computer"))
        val fresh = api.eventsRequest(null)
        assertEquals(listOf("api", "cbox", "events"), fresh.url.pathSegments)
        assertEquals("1", fresh.url.queryParameter("computer"))
        assertNull(fresh.url.queryParameter("after"))
        assertNull(fresh.header("Last-Event-ID"))
        val resumed = api.eventsRequest("b-7")
        assertEquals("1", resumed.url.queryParameter("computer"))
        assertEquals("b-7", resumed.url.queryParameter("after"))
        assertEquals("b-7", resumed.header("Last-Event-ID"))
        assertEquals("Bearer test-token", resumed.header("Authorization"))
    }

    @Test fun endReturnsTheArchivedSession() = runBlocking {
        var archives = 0
        val s = cboxEndOrArchive({ CBoxJson.sessionBox(archived) }, { archives++; fail("no fallback"); throw AssertionError() })
        assertEquals(CBoxState.Archived, s.state)
        assertFalse(s.window)
        assertEquals(0, archives)
    }

    @Test fun anOlderPcWithoutEndIsArchivedInstead() = runBlocking {
        val calls = mutableListOf<String>()
        val s = cboxEndOrArchive(
            { calls += "end"; throw CBoxHttpException(404, "not_found", "The requested item was not found.") },
            { calls += "archive"; CBoxJson.sessionBox(archived) },
        )
        assertEquals(listOf("end", "archive"), calls)
        assertEquals(CBoxState.Archived, s.state)
    }

    @Test fun aFailedKillIsReportedAndNotPapered() = runBlocking {
        val calls = mutableListOf<String>()
        for ((code, error) in listOf(500 to "close_failed", 409 to "busy")) {
            try {
                cboxEndOrArchive({ throw CBoxHttpException(code, error, CBoxHttp.errorText(code, """{"error": "$error"}""")) },
                    { calls += "archive"; CBoxJson.sessionBox(archived) })
                fail("expected $error")
            } catch (e: CBoxHttpException) {
                assertEquals(error, e.error)
            }
        }
        assertTrue("never archived behind a failed kill", calls.isEmpty())
        assertEquals("Couldn't stop Claude on the PC. Try again.", CBoxHttp.errorText(500, """{"error": "close_failed"}"""))
    }

    @Test fun aServiceWithoutEndArchives() {
        val calls = mutableListOf<String>()
        val base = CBoxEndFake(calls)
        runBlocking { base.end("s-9") }
        assertEquals(listOf("patch s-9 archived=true"), calls)
    }

    @Test fun inputRacedDecodesAndReads() {
        val raced = CBoxJson.inputRaced("input_raced", """{"session_id": "s-1", "input": "message", "at": 12.5}""")
        assertEquals(CBoxInputRaced("s-1", "message", 12.5), raced)
        assertNull(CBoxJson.inputRaced("status", """{"session_id": "s-1"}"""))
        assertNull(CBoxJson.inputRaced("input_raced", """{"input": "message"}"""))
        assertNull(CBoxJson.inputRaced("input_raced", "not json"))
        assertEquals("message", CBoxJson.inputRaced("input_raced", """{"session_id": 7}""")?.input)
        assertNull("not a CBoxEvent: the store never sees it", CBoxJson.event("input_raced", """{"session_id": "s-1"}"""))
        assertEquals("A dialog appeared on the PC as your message went out — it may have answered it. Check the chat.",
            cboxRacedText("message"))
        assertTrue(cboxRacedText("keys").contains("your keys"))
        assertTrue(cboxRacedText("choice").contains("your choice"))
        assertTrue(cboxTerminalOnly("prompt_clipped"))
        assertTrue(cboxTerminalOnly("prompt_terminal_only"))
        assertFalse(cboxTerminalOnly("stale_prompt"))
    }
}

/** Only what End's default needs; everything else is unused here. */
private class CBoxEndFake(private val calls: MutableList<String>) : CBoxService {
    private fun no(): Nothing = throw UnsupportedOperationException()
    override suspend fun patch(id: String, title: String?, archived: Boolean?): CBoxSession {
        calls += "patch $id archived=$archived"
        return CBoxJson.sessionBox("""{"session": {"id": "$id", "state": "archived"}}""")
    }
    override suspend fun sessions(archived: Boolean) = no()
    override suspend fun session(id: String, before: Int?, limit: Int?) = no()
    override suspend fun create(cwd: String, model: String?, effort: String?, text: String?, clientId: String?) = no()
    override suspend fun send(id: String, text: String, clientId: String?, attachmentIds: List<String>) = no()
    override suspend fun interrupt(id: String) = no()
    override suspend fun keys(id: String, keys: List<String>) = no()
    override suspend fun choose(id: String, revision: Long, optionId: String) = no()
    override suspend fun show(id: String) = no()
    override suspend fun close(id: String) = no()
    override suspend fun resume(id: String) = no()
    override suspend fun viewerAvailable() = no()
    override fun events(after: String?) = no()
}
