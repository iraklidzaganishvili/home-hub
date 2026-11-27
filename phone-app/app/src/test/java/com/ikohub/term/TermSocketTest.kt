package com.ikohub.term

import java.io.IOException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import okhttp3.Request
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** A fake socket as lossy as the real one: receive throws once closed, send fails once closed. */
private class FakeSocket : TermWebSocket {
    val incoming = Channel<SocketMessage>(Channel.UNLIMITED)
    val sent = mutableListOf<SocketMessage>()
    var closed = false

    override suspend fun send(message: SocketMessage) {
        if (closed) throw IOException("closed")
        sent += message
    }

    override suspend fun receive(): SocketMessage = incoming.receive()

    override fun close() {
        closed = true
        incoming.close(IOException("closed"))
    }

    fun push(frame: TermFrame) = incoming.trySend(frame.message)
    fun drop() = incoming.close(IOException("connection reset"))
    val binary get() = sent.filterIsInstance<SocketMessage.Binary>()
    val texts get() = sent.filterIsInstance<SocketMessage.Text>().map { it.text }
}

private class Harness(scope: CoroutineScope, results: List<Any>, maxFailures: Int = 8, val withRequest: Boolean = true) {
    val queue = ArrayDeque(results)
    val requests = mutableListOf<Request>()
    val sleeps = mutableListOf<Double>()
    var now = 0.0
    val output = mutableListOf<Byte>()
    val states = mutableListOf<TermConnState>()
    val opens = mutableListOf<Int>()

    val term = TermSocket(
        scope,
        makeRequest = { if (withRequest) Request.Builder().url("http://100.64.0.20:8791/api/term/ws?console=c1").build() else null },
        factory = { req ->
            requests += req
            when (val next = queue.removeFirstOrNull() ?: IOException("no more")) {
                is FakeSocket -> next
                is Exception -> throw next
                else -> error("bad result")
            }
        },
        backoff = TermBackoff(maxFailures = maxFailures),
        sleep = { d -> sleeps += d; now += d; yield() },
        clock = { now },
    ).also { t ->
        t.onOutput = { output += it.toList() }
        t.onOpen = { opens += requests.size }
    }
}

/** Lets the single-threaded runBlocking loop run the socket's coroutines until [cond] holds. */
private suspend fun settle(cond: () -> Boolean) {
    withTimeout(5_000) { while (!cond()) yield() }
}

class TermSocketTest {
    @Test fun opensFeedsOutputInOrderAndExits() = runBlocking {
        val s = FakeSocket()
        val h = Harness(this, listOf(s))
        h.term.resize(100, 30)
        h.term.start()
        settle { h.term.state.value == TermConnState.Open }
        // The size known before connecting goes out as soon as the socket opens.
        settle { s.texts.isNotEmpty() }
        assertEquals(listOf("""{"cols":100,"rows":30,"t":"resize"}"""), s.texts)
        s.push(TermFrame.Output("ab".toByteArray()))
        s.push(TermFrame.Output("cd".toByteArray()))
        s.push(TermFrame.Exit(0))
        settle { h.term.state.value is TermConnState.Exited }
        assertEquals("abcd", String(h.output.toByteArray()))
        assertEquals(TermConnState.Exited(0), h.term.state.value)
        assertTrue(s.closed)
        assertEquals(1, h.requests.size)
        assertEquals(listOf(1), h.opens)
    }

    @Test fun serverErrorFailsWithoutRetry() = runBlocking {
        val s = FakeSocket()
        val h = Harness(this, listOf(s, FakeSocket()))
        h.term.start()
        s.push(TermFrame.Error("At most 4 viewers per terminal"))
        settle { h.term.state.value is TermConnState.Failed }
        assertEquals(TermConnState.Failed("At most 4 viewers per terminal"), h.term.state.value)
        assertEquals(1, h.requests.size)
    }

    @Test fun refusedUpgradeFailsImmediately() = runBlocking {
        val h = Harness(this, listOf(TermRefused("Access denied. Check the API token.")))
        h.term.start()
        settle { h.term.state.value is TermConnState.Failed }
        assertEquals(TermConnState.Failed("Access denied. Check the API token."), h.term.state.value)
        assertTrue(h.sleeps.isEmpty())
    }

    @Test fun reconnectsWithBackoffThenOpens() = runBlocking {
        val s = FakeSocket()
        val h = Harness(this, listOf(IOException("down"), IOException("down"), s))
        h.term.start()
        settle { h.term.state.value == TermConnState.Open }
        assertEquals(listOf(0.5, 1.0), h.sleeps)
        assertEquals(3, h.requests.size)
        h.term.stop()
    }

    @Test fun givesUpAfterMaxFailures() = runBlocking {
        val h = Harness(this, List(10) { IOException("down") }, maxFailures = 3)
        h.term.start()
        settle { h.term.state.value is TermConnState.Failed }
        assertEquals(3, h.requests.size)
        assertEquals(listOf(0.5, 1.0), h.sleeps)
        assertEquals(TermConnState.Failed("Can't reach the terminal."), h.term.state.value)
    }

    @Test fun dropAfterOutputReconnectsFreshAndResendsSize() = runBlocking {
        val first = FakeSocket()
        val second = FakeSocket()
        val h = Harness(this, listOf(first, second))
        h.term.start()
        settle { h.term.state.value == TermConnState.Open }
        h.term.resize(80, 24)
        settle { first.texts.size == 1 }
        h.term.resize(80, 24) // unchanged: not re-sent
        first.push(TermFrame.Output("x".toByteArray()))
        settle { h.output.size == 1 }
        first.drop()
        settle { h.requests.size == 2 && h.term.state.value == TermConnState.Open }
        settle { second.texts.isNotEmpty() }
        // A socket that delivered output resets the failure run: first retry waits the base delay.
        assertEquals(listOf(0.5), h.sleeps)
        assertEquals(listOf("""{"cols":80,"rows":24,"t":"resize"}"""), first.texts)
        assertEquals(listOf("""{"cols":80,"rows":24,"t":"resize"}"""), second.texts)
        assertEquals(listOf(1, 2), h.opens)
        h.term.stop()
    }

    @Test fun acceptThenDropServerStillBacksOff() = runBlocking {
        val h = Harness(this, List(4) { FakeSocket().also { it.drop() } }, maxFailures = 4)
        h.term.start()
        settle { h.term.state.value is TermConnState.Failed }
        assertEquals(listOf(0.5, 1.0, 2.0), h.sleeps)
    }

    @Test fun inputIsDroppedUntilOpenThenPacedInChunks() = runBlocking {
        val s = FakeSocket()
        val h = Harness(this, listOf(s))
        h.term.send("lost".toByteArray())
        h.term.start()
        settle { h.term.state.value == TermConnState.Open }
        val paste = ByteArray(80 * 1024) { (it % 253).toByte() }
        h.term.send(paste)
        settle { s.binary.sumOf { it.bytes.size } == paste.size }
        assertTrue(s.binary.all { it.bytes.size <= TermFrame.INPUT_CHUNK })
        assertArrayEquals(paste, s.binary.flatMap { it.bytes.toList() }.toByteArray())
        // 32 KiB burst, then 48 KiB at 30 KiB/s: the pump had to wait about 1.6 s of fake time.
        assertTrue("waited ${h.now}", h.now in 1.5..1.8)
        h.term.stop()
    }

    @Test fun stopDetachesAndGoesIdle() = runBlocking {
        val s = FakeSocket()
        val h = Harness(this, listOf(s, FakeSocket()))
        h.term.start()
        settle { h.term.state.value == TermConnState.Open }
        h.term.start() // no-op while open
        h.term.stop()
        assertEquals(TermConnState.Idle, h.term.state.value)
        assertTrue(s.closed)
        assertEquals(1, h.requests.size)
        h.term.send("x".toByteArray())
        assertTrue(s.binary.isEmpty())
    }

    @Test fun startAgainAfterExitReattaches() = runBlocking {
        val first = FakeSocket()
        val second = FakeSocket()
        val h = Harness(this, listOf(first, second))
        h.term.start()
        first.push(TermFrame.Exit(null))
        settle { h.term.state.value == TermConnState.Exited(null) }
        h.term.start()
        settle { h.term.state.value == TermConnState.Open && h.requests.size == 2 }
        h.term.stop()
    }

    @Test fun missingRequestFails() = runBlocking {
        val h = Harness(this, emptyList(), withRequest = false)
        h.term.start()
        settle { h.term.state.value is TermConnState.Failed }
        assertTrue(h.requests.isEmpty())
    }
}
