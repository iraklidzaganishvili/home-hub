package com.ikohub

import com.ikohub.notify.PhoneWake
import com.ikohub.notify.PhoneWake.Request
import java.io.ByteArrayInputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.*
import org.junit.Test

class PhoneWakeTest {
    private fun head(line: String = "POST /hub/wake HTTP/1.1", auth: String? = "Bearer tok") =
        listOfNotNull(line, "Host: 100.70.0.1:8795", auth?.let { "authorization: $it" }).joinToString("\r\n")

    @Test fun tailnetRangesOnly() {
        for (ok in listOf("100.64.0.1", "100.127.255.254", "100.64.0.10", "fd7a:115c:a1e0::5"))
            assertTrue(ok, PhoneWake.isTailnet(InetAddress.getByName(ok)))
        for (no in listOf("100.63.255.255", "100.128.0.1", "192.168.1.5", "127.0.0.1", "fd7a:115c:a1e1::1", "::1"))
            assertFalse(no, PhoneWake.isTailnet(InetAddress.getByName(no)))
    }

    @Test fun wakeNeedsPostToTheWakePathWithTheToken() {
        assertEquals(Request.Wake(mail = true), PhoneWake.parse(head(), """{"reasons":["mail","other"]}""", "tok"))
        assertEquals(Request.Refuse(401), PhoneWake.parse(head(auth = null), "", "tok"))
        assertEquals(Request.Refuse(401), PhoneWake.parse(head(auth = "Bearer to"), "", "tok"))
        assertEquals(Request.Refuse(401), PhoneWake.parse(head(auth = "Bearer tok"), "", " "))
        assertEquals(Request.Refuse(404), PhoneWake.parse(head("POST /other HTTP/1.1"), "", "tok"))
        assertEquals(Request.Refuse(405), PhoneWake.parse(head("GET /hub/wake HTTP/1.1"), "", "tok"))
        assertEquals(Request.Refuse(400), PhoneWake.parse(head("nonsense"), "", "tok"))
    }

    @Test fun anUnreadableBodyDoesEverything() {
        assertEquals(Request.Wake(mail = true, agenda = true), PhoneWake.parse(head(), "", "tok"))
        assertEquals(Request.Wake(agenda = true), PhoneWake.parse(head(), """{"reasons":["agenda"]}""", "tok"))
        assertEquals(Request.Wake(mail = true), PhoneWake.parse(head(), """{"reasons":["mail"]}""", "tok"))
    }

    @Test fun readsHeadAndBodyAndRefusesOversizedRequests() {
        val body = """{"reasons":["agenda"]}"""
        val raw = head() + "\r\nContent-Length: ${body.length}\r\n\r\n" + body
        assertEquals(head() + "\r\nContent-Length: ${body.length}" to body,
            PhoneWake.read(ByteArrayInputStream(raw.toByteArray())))
        assertNull(PhoneWake.read(ByteArrayInputStream((head() + "\r\nContent-Length: 999999\r\n\r\n").toByteArray())))
        assertNull(PhoneWake.read(ByteArrayInputStream(("X".repeat(20_000)).toByteArray())))
        assertNull(PhoneWake.read(ByteArrayInputStream((head() + "\r\nContent-Length: 10\r\n\r\nabc").toByteArray())))
    }

    private fun exchange(request: String, token: String = "tok", fromTailnet: Boolean = true,
        handled: Boolean = true): Pair<String, List<Request.Wake>> = runBlocking {
        ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { server ->
            val woke = mutableListOf<Request.Wake>()
            val serving = async(Dispatchers.IO) {
                PhoneWake.serve(server.accept(), token, { fromTailnet }) { woke += it; handled }
            }
            val reply = withContext(Dispatchers.IO) {
                Socket(server.inetAddress, server.localPort).use { client ->
                    client.getOutputStream().write(request.toByteArray())
                    client.getInputStream().readBytes().toString(Charsets.UTF_8)
                }
            }
            serving.await()
            reply to woke
        }
    }

    @Test fun servesAWakeAndAnswersAfterTheReadsFinished() {
        val body = """{"reasons":["mail"]}"""
        val (reply, woke) = exchange(head() + "\r\nContent-Length: ${body.length}\r\n\r\n" + body)
        assertTrue(reply, reply.startsWith("HTTP/1.1 200 "))
        assertEquals(listOf(Request.Wake(mail = true)), woke)
    }

    @Test fun aFailedReadAnswers503SoTheServerRetries() {
        val (reply, woke) = exchange(head() + "\r\n\r\n", handled = false)
        assertTrue(reply, reply.startsWith("HTTP/1.1 503 "))
        assertEquals(1, woke.size)
    }

    @Test fun aWrongTokenWakesNothingAndAPeerOffTheTailnetGetsNoAnswer() {
        val (reply, woke) = exchange(head(auth = "Bearer nope") + "\r\n\r\n")
        assertTrue(reply, reply.startsWith("HTTP/1.1 401 "))
        assertTrue(woke.isEmpty())
        val (silent, none) = exchange(head() + "\r\n\r\n", fromTailnet = false)
        assertEquals("", silent)
        assertTrue(none.isEmpty())
    }
}
