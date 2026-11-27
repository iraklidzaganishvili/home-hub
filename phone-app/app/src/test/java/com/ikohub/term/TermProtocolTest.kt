package com.ikohub.term

import com.ikohub.HubApi
import com.ikohub.HubConfig
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TermProtocolTest {
    @Test fun resizeEncodesSortedJsonAndClamps() {
        assertEquals(SocketMessage.Text("""{"cols":80,"rows":24,"t":"resize"}"""), TermFrame.Resize(80, 24).message)
        assertEquals(SocketMessage.Text("""{"cols":1,"rows":1000,"t":"resize"}"""), TermFrame.Resize(0, 5000).message)
    }

    @Test fun inputAndOutputAreBinary() {
        val bytes = byteArrayOf(1, 2, 3)
        assertEquals(SocketMessage.Binary(bytes), TermFrame.Input(bytes).message)
        assertEquals(TermFrame.Output(bytes), TermFrame.decode(SocketMessage.Binary(bytes)))
    }

    @Test fun decodesServerControlFrames() {
        assertEquals(TermFrame.Exit(0), TermFrame.decode(SocketMessage.Text("""{"t":"exit","code":0}""")))
        assertEquals(TermFrame.Exit(3), TermFrame.decode(SocketMessage.Text("""{"code":3,"t":"exit"}""")))
        // The reference app broker sends "code": null when the child's status is unknown.
        assertEquals(TermFrame.Exit(null), TermFrame.decode(SocketMessage.Text("""{"t":"exit","code":null}""")))
        assertEquals(TermFrame.Error("bad control frame"),
            TermFrame.decode(SocketMessage.Text("""{"t":"error","msg":"bad control frame"}""")))
        assertEquals(TermFrame.Error("error"), TermFrame.decode(SocketMessage.Text("""{"t":"error"}""")))
    }

    @Test fun ignoresUnknownAndMalformedText() {
        assertNull(TermFrame.decode(SocketMessage.Text("not json")))
        assertNull(TermFrame.decode(SocketMessage.Text("""{"t":"resize","cols":1,"rows":1}""")))
        assertNull(TermFrame.decode(SocketMessage.Text("""{"x":1}""")))
        assertNull(TermFrame.decode(SocketMessage.Text("[]")))
    }

    @Test fun serverFramesRoundTrip() {
        for (frame in listOf(TermFrame.Exit(7), TermFrame.Exit(null), TermFrame.Error("quote \" and \n newline"))) {
            assertEquals(frame, TermFrame.decode(frame.message))
        }
        val text = (TermFrame.Error("x").message as SocketMessage.Text).text
        assertEquals("error", JSONObject(text).getString("t"))
    }

    @Test fun inputFramesChunk() {
        assertTrue(TermFrame.inputFrames(ByteArray(0)).isEmpty())
        val data = ByteArray(40 * 1024) { (it % 251).toByte() }
        val frames = TermFrame.inputFrames(data)
        assertEquals(listOf(16384, 16384, 8192), frames.map { it.bytes.size })
        assertArrayEquals(data, frames.flatMap { it.bytes.toList() }.toByteArray())
        assertEquals(listOf(3, 3, 1), TermFrame.inputFrames(ByteArray(7), chunk = 3).map { it.bytes.size })
        // Chunk is capped at the server's max frame.
        assertEquals(64 * 1024, TermFrame.inputFrames(ByteArray(100_000), chunk = 1_000_000)[0].bytes.size)
    }

    @Test fun tokenBucketPacesUnderServerRate() {
        val b = TermTokenBucket(now = 0.0)
        assertEquals(16384, b.take(16384, 0.0))
        assertEquals(16384, b.take(20000, 0.0))
        assertEquals(0, b.take(1, 0.0))
        assertEquals(1.0, b.wait(30 * 1024, 0.0), 1e-9)
        assertEquals(0.0, b.wait(1024, 1.0), 1e-9)
        assertEquals(1024, b.take(1024, 1.0 / 30))
        // Never refills past capacity.
        assertEquals(32 * 1024, b.take(1_000_000, 100.0))
        // Clock going backwards does not mint tokens.
        assertEquals(0, b.take(10, 50.0))
    }

    @Test fun backoffDoublesToCap() {
        val b = TermBackoff()
        assertEquals(listOf(0.5, 1.0, 2.0, 4.0, 8.0, 10.0, 10.0), (1..7).map { b.delay(it) })
        assertEquals(8, b.maxFailures)
    }

    @Test fun socketRequestUsesHeaderNotQueryForToken() {
        val api = TermApi(HubApi(HubConfig("http://100.64.0.10:8790", "http://100.64.0.20:8791", "tok-1")))
        val console = api.socketRequest(TermTarget.Console("ab12cd34"))
        assertEquals("/api/term/ws", console.url.encodedPath)
        assertEquals("ab12cd34", console.url.queryParameter("console"))
        assertNull(console.url.queryParameter("session"))
        assertNull(console.url.queryParameter("token"))
        assertEquals("Bearer tok-1", console.header("Authorization"))
        val session = api.socketRequest(TermTarget.Session("6f1c2d3e-0000-4000-8000-123456789abc"))
        assertEquals("6f1c2d3e-0000-4000-8000-123456789abc", session.url.queryParameter("session"))
        assertTrue(runCatching { api.socketRequest(TermTarget.Console("../x")) }.isFailure)
    }

    @Test fun parsesTargetsAndConsolesDefensively() {
        val targets = parseTargets("""{"targets":[{"id":"laptop","name":"laptop"},{"id":"pi"},
            {"id":"bad id","name":"x"},{"id":"pc","name":"pc (PowerShell)"},7]}""")
        assertEquals(listOf(TermTargetInfo("laptop", "laptop"), TermTargetInfo("pi", "pi"),
            TermTargetInfo("pc", "pc (PowerShell)")), targets)
        val consoles = parseConsoles("""{"consoles":[{"id":"a1","target":"pi","created":1.5},
            {"id":"a2","target":"pc"},{"id":"","target":"pc"},{"target":"pi"}]}""")
        assertEquals(listOf(TermConsole("a1", "pi", 1.5), TermConsole("a2", "pc", null)), consoles)
        assertTrue(parseConsoles("{}").isEmpty())
        assertTrue(parseTargets("{}").isEmpty())
    }

    @Test fun parsesPerTargetHealth() {
        val targets = parseTargets("""{"targets":[
            {"id":"laptop","name":"laptop","status":"auth","message":"laptop refused this PC's SSH key."},
            {"id":"pi","name":"pi","status":"unreachable","message":null},
            {"id":"pc","name":"pc","status":"ok","message":null},
            {"id":"x1","status":"checking"},
            {"id":"x2","status":"Bad Status!","message":"   "}]}""")
        assertEquals(TermTargetInfo("laptop", "laptop", "auth", "laptop refused this PC's SSH key."), targets[0])
        assertEquals("laptop refused this PC's SSH key.", targets[0].problem)
        assertEquals(false, targets[0].ready)
        assertEquals(TermTargetInfo("pi", "pi", "unreachable", null), targets[1])
        assertEquals("pi isn't reachable from the PC.", targets[1].problem)
        assertEquals(true, targets[2].ready)
        assertNull(targets[2].problem)
        assertEquals(true, targets[3].ready)
        assertEquals(TermTargetInfo("x2", "x2", "ok", null), targets[4])
    }

    @Test fun neverOffersGiosMachine() {
        val shown = visibleTargets(listOf(TermTargetInfo("guest-arch", "guest-arch"), TermTargetInfo("pi", "pi"),
            TermTargetInfo("GUEST", "GUEST")))
        assertEquals(listOf("pi"), shown.map { it.id })
    }

    @Test fun consoleLabelsNumberDuplicates() {
        val targets = listOf(TermTargetInfo("pi", "pi"), TermTargetInfo("pc", "PowerShell"))
        val consoles = listOf(TermConsole("1", "pi", null), TermConsole("2", "pc", null), TermConsole("3", "pi", null))
        assertEquals(listOf("pi 1", "PowerShell", "pi 2"), consoleLabels(consoles, targets))
    }

    @Test fun refusalsAreFinalOnlyForClientErrors() {
        assertEquals("Access denied. Check the API token.", refusalMessage(401))
        assertTrue(refusalMessage(404) != null && refusalMessage(409) != null && refusalMessage(400) != null)
        assertNull(refusalMessage(503))
        assertNull(refusalMessage(null))
    }

    @Test fun statusTextPerState() {
        assertNull(statusText(TermConnState.Open))
        assertEquals("Session ended.", statusText(TermConnState.Exited(null)))
        assertEquals("Session ended (code 2).", statusText(TermConnState.Exited(2)))
        assertEquals("nope", statusText(TermConnState.Failed("nope")))
    }
}
