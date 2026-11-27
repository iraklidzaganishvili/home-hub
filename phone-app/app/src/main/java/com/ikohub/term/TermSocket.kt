package com.ikohub.term

import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString

/** One open term WebSocket. Seam so tests can fake it. */
interface TermWebSocket {
    /** Throws [IOException] when the socket is gone. */
    suspend fun send(message: SocketMessage)

    /** Next message; throws when the socket closes. */
    suspend fun receive(): SocketMessage

    fun close()
}

/** The server refused the upgrade (bad token, unknown console, limits): retrying won't help. */
class TermRefused(message: String) : IOException(message)

/** Opens a socket and returns once the upgrade succeeded; throws [TermRefused] or [IOException] otherwise. */
typealias TermSocketFactory = suspend (Request) -> TermWebSocket

/** User-facing reason for a refused upgrade, or null when the failure is worth retrying. */
internal fun refusalMessage(code: Int?): String? = when (code) {
    400 -> "The PC refused this terminal."
    401, 403 -> "Access denied. Check the API token."
    404 -> "This terminal is gone or consoles are off on the PC."
    409 -> "Too many viewers on this terminal."
    else -> null
}

/** OkHttp-backed term socket. The Bearer header rides on the request (never in the query). */
class OkHttpTermSocket private constructor() : TermWebSocket {
    private val incoming = Channel<SocketMessage>(Channel.UNLIMITED)
    private val opened = CompletableDeferred<Unit>()
    private lateinit var socket: WebSocket

    private val listener = object : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) {
            opened.complete(Unit)
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            incoming.trySend(SocketMessage.Text(text))
        }

        override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
            incoming.trySend(SocketMessage.Binary(bytes.toByteArray()))
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            webSocket.close(1000, null)
            incoming.close(IOException("The PC closed the terminal."))
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
            incoming.close(IOException("The PC closed the terminal."))
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            val error = refusalMessage(response?.code)?.let(::TermRefused) ?: IOException("Terminal connection lost.", t)
            opened.completeExceptionally(error)
            incoming.close(error)
        }
    }

    override suspend fun send(message: SocketMessage) {
        val ok = when (message) {
            is SocketMessage.Text -> socket.send(message.text)
            is SocketMessage.Binary -> socket.send(message.bytes.toByteString())
        }
        if (!ok) throw IOException("Terminal connection lost.")
    }

    override suspend fun receive(): SocketMessage = incoming.receive()

    override fun close() {
        socket.close(1000, null)
        incoming.close()
    }

    companion object {
        fun factory(client: OkHttpClient): TermSocketFactory = { request ->
            val term = OkHttpTermSocket()
            term.socket = client.newWebSocket(request, term.listener)
            try {
                term.opened.await()
            } catch (error: Throwable) {
                term.socket.cancel()
                throw error
            }
            term
        }
    }
}

/**
 * The phone side of one terminal: bytes in/out over the term WebSocket, resize, paced input, reconnect
 * with backoff. Runs in [scope] (the UI's main scope in the app), so [onOutput] is called there, in order.
 */
class TermSocket(
    private val scope: CoroutineScope,
    /** Asked on every (re)connect, so a changed token is picked up; null -> failed. */
    private val makeRequest: () -> Request?,
    private val factory: TermSocketFactory,
    private val backoff: TermBackoff = TermBackoff(),
    private val sleep: suspend (Double) -> Unit = { delay((it * 1000).toLong()) },
    private val clock: () -> Double = { System.nanoTime() / 1e9 },
    bucket: TermTokenBucket? = null,
) {
    private val _state = MutableStateFlow<TermConnState>(TermConnState.Idle)
    val state: StateFlow<TermConnState> = _state.asStateFlow()

    /** Pty bytes from the server, in order. */
    var onOutput: ((ByteArray) -> Unit)? = null

    /** Called on every (re)attach, before the first output frame (the PC repaints the screen on attach). */
    var onOpen: (() -> Unit)? = null

    private val bucket = bucket ?: TermTokenBucket(now = clock())
    private var loop: Job? = null
    private var pump: Job? = null
    private var socket: TermWebSocket? = null
    private val pending = java.io.ByteArrayOutputStream()
    private var size: Pair<Int, Int>? = null
    private var sentSize: Pair<Int, Int>? = null

    /** Connects (or reattaches after exited/failed). No-op while connecting/open/reconnecting. */
    fun start() {
        if (loop?.isActive == true) return
        loop = scope.launch { run() }
    }

    /** Detaches (closes the socket; the remote session keeps running). */
    fun stop() {
        loop?.cancel(); loop = null
        pump?.cancel(); pump = null
        socket?.close(); socket = null
        pending.reset()
        sentSize = null
        _state.value = TermConnState.Idle
    }

    /** Bytes typed in the terminal. Dropped while not open (a dead pty can't take them). */
    fun send(bytes: ByteArray) {
        if (_state.value != TermConnState.Open || bytes.isEmpty()) return
        pending.write(bytes)
        if (pump?.isActive != true) pump = scope.launch { drain() }
    }

    /** New grid size. Sent when it changes; re-sent on every reconnect. */
    fun resize(cols: Int, rows: Int) {
        val s = TermFrame.clamp(cols) to TermFrame.clamp(rows)
        size = s
        val sock = socket
        if (_state.value != TermConnState.Open || sock == null || sentSize == s) return
        sentSize = s
        scope.launch { runCatching { sock.send(TermFrame.Resize(s.first, s.second).message) } }
    }

    private suspend fun run() {
        var failures = 0
        while (true) {
            if (failures > 0) {
                if (failures >= backoff.maxFailures) {
                    _state.value = TermConnState.Failed("Can't reach the terminal.")
                    return
                }
                val d = backoff.delay(failures)
                _state.value = TermConnState.Reconnecting(failures, d)
                sleep(d)
            } else {
                _state.value = TermConnState.Connecting
            }
            val request = runCatching { makeRequest() }.getOrNull()
            if (request == null) {
                _state.value = TermConnState.Failed("Set a valid API token in Settings.")
                return
            }
            val sock = try {
                factory(request)
            } catch (error: CancellationException) {
                throw error
            } catch (error: TermRefused) {
                _state.value = TermConnState.Failed(error.message ?: "Refused.")
                return
            } catch (error: Exception) {
                failures += 1
                continue
            }
            socket = sock
            sentSize = null
            onOpen?.invoke()
            _state.value = TermConnState.Open
            size?.let { (c, r) -> resize(c, r) }
            var gotFrame = false
            try {
                while (true) {
                    val frame = TermFrame.decode(sock.receive())
                    if (!gotFrame) {
                        // Only a socket that delivered something resets the failure run (an accept-then-drop
                        // server would otherwise loop forever at the shortest delay).
                        gotFrame = true
                        failures = 0
                    }
                    when (frame) {
                        is TermFrame.Output -> onOutput?.invoke(frame.bytes)
                        is TermFrame.Exit -> {
                            drop(sock)
                            _state.value = TermConnState.Exited(frame.code)
                            return
                        }
                        is TermFrame.Error -> {
                            drop(sock)
                            _state.value = TermConnState.Failed(frame.msg)
                            return
                        }
                        else -> Unit
                    }
                }
            } catch (error: CancellationException) {
                drop(sock)
                throw error
            } catch (error: Exception) {
                drop(sock)
                failures += 1
            }
        }
    }

    private fun drop(sock: TermWebSocket) {
        sock.close()
        if (socket === sock) socket = null
        pump?.cancel(); pump = null
        pending.reset()
        sentSize = null
    }

    private suspend fun drain() {
        while (pending.size() > 0) {
            val sock = socket ?: return
            val want = minOf(pending.size(), TermFrame.INPUT_CHUNK)
            val n = bucket.take(want, clock())
            if (n == 0) {
                sleep(maxOf(bucket.wait(want, clock()), 0.01))
                continue
            }
            val all = pending.toByteArray()
            pending.reset()
            pending.write(all, n, all.size - n)
            try {
                sock.send(SocketMessage.Binary(all.copyOfRange(0, n)))
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                return
            }
        }
    }
}
