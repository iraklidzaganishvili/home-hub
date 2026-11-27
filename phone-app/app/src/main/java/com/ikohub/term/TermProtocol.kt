package com.ikohub.term

import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import org.json.JSONObject

// Console / terminal WebSocket (`GET /api/term/ws` on pc-agent), same wire protocol as the reference app broker
// (web-app backend/the Python prototype's term.py) and the iOS client (the reference app's UI kit TermProtocol.swift):
// binary frames = raw pty bytes both ways; text frames = JSON. Client `{"t":"resize","cols","rows"}`;
// server `{"t":"exit","code"}`, `{"t":"error","msg"}`. Max frame 64 KiB, input <= 32 KiB/s (server token
// bucket), heartbeat 20 s. Closing the socket only detaches.

/** What a terminal attaches to: a console (fixed target shell) or a Claude box session. */
sealed class TermTarget {
    abstract val id: String

    /** The single query parameter the WS route takes (`?console=` or `?session=`). */
    abstract val query: Pair<String, String>

    data class Console(override val id: String) : TermTarget() {
        override val query get() = "console" to id
    }

    data class Session(override val id: String) : TermTarget() {
        override val query get() = "session" to id
    }
}

/** One WebSocket message as it travels: text or binary. */
sealed class SocketMessage {
    data class Text(val text: String) : SocketMessage()

    class Binary(val bytes: ByteArray) : SocketMessage() {
        override fun equals(other: Any?) = other is Binary && bytes.contentEquals(other.bytes)
        override fun hashCode() = bytes.contentHashCode()
        override fun toString() = "Binary(${bytes.size} bytes)"
    }
}

/** One frame on the term socket, either direction. */
sealed class TermFrame {
    /** Client -> server: bytes typed (binary). */
    class Input(val bytes: ByteArray) : TermFrame() {
        override fun equals(other: Any?) = other is Input && bytes.contentEquals(other.bytes)
        override fun hashCode() = bytes.contentHashCode()
    }

    /** Server -> client: pty bytes (binary). */
    class Output(val bytes: ByteArray) : TermFrame() {
        override fun equals(other: Any?) = other is Output && bytes.contentEquals(other.bytes)
        override fun hashCode() = bytes.contentHashCode()
    }

    /** Client -> server: grid size (clamped to 1..[MAX_DIMENSION]). */
    data class Resize(val cols: Int, val rows: Int) : TermFrame()

    /** Server -> client: the attached process ended. Do not reconnect. `code` may be null on the wire. */
    data class Exit(val code: Int?) : TermFrame()

    /** Server -> client: refused or broken. Do not reconnect. */
    data class Error(val msg: String) : TermFrame()

    /** Wire form. Server-only frames encode too (tests and fakes). */
    val message: SocketMessage
        get() = when (this) {
            is Input -> SocketMessage.Binary(bytes)
            is Output -> SocketMessage.Binary(bytes)
            is Resize -> SocketMessage.Text("""{"cols":${clamp(cols)},"rows":${clamp(rows)},"t":"resize"}""")
            is Exit -> SocketMessage.Text("""{"code":${code ?: "null"},"t":"exit"}""")
            is Error -> SocketMessage.Text(JSONObject().put("msg", msg).put("t", "error").toString())
        }

    companion object {
        const val MAX_FRAME = 64 * 1024
        /** Client-side input chunk: well under [MAX_FRAME], small enough to pace smoothly. */
        const val INPUT_CHUNK = 16 * 1024
        const val MAX_DIMENSION = 1000

        fun clamp(n: Int) = min(max(n, 1), MAX_DIMENSION)

        /** A server message -> frame. Binary is always output; unknown or malformed text -> null (ignored). */
        fun decode(message: SocketMessage): TermFrame? = when (message) {
            is SocketMessage.Binary -> Output(message.bytes)
            is SocketMessage.Text -> {
                val obj = runCatching { JSONObject(message.text) }.getOrNull()
                when (obj?.optString("t")) {
                    "exit" -> Exit(obj.opt("code").let { (it as? Number)?.toInt() })
                    "error" -> Error(obj.optString("msg").ifEmpty { "error" })
                    else -> null
                }
            }
        }

        /** Splits typed/pasted bytes into input frames of at most [chunk] bytes. */
        fun inputFrames(bytes: ByteArray, chunk: Int = INPUT_CHUNK): List<Input> {
            if (bytes.isEmpty()) return emptyList()
            val size = chunk.coerceIn(1, MAX_FRAME)
            return (bytes.indices step size).map { Input(bytes.copyOfRange(it, min(it + size, bytes.size))) }
        }
    }
}

/** Client-side pacing so a big paste never trips the server's 32 KiB/s bucket: slightly under its rate, same burst. */
class TermTokenBucket(
    val capacity: Double = 32.0 * 1024,
    val rate: Double = 30.0 * 1024,
    now: Double = 0.0,
) {
    var tokens = capacity
        private set
    private var last = now

    private fun refill(now: Double) {
        if (now > last) tokens = min(capacity, tokens + (now - last) * rate)
        last = max(last, now)
    }

    /** Takes up to [want] bytes' worth; returns how many may go now (0 = wait). */
    fun take(want: Int, now: Double): Int {
        refill(now)
        val n = min(want, tokens.toInt())
        tokens -= n
        return n
    }

    /** Seconds until [n] bytes (capped at capacity) are available. */
    fun wait(n: Int, now: Double): Double {
        val t = if (now > last) min(capacity, tokens + (now - last) * rate) else tokens
        val need = min(n.toDouble(), capacity) - t
        return if (need <= 0) 0.0 else need / rate
    }
}

/**
 * Reconnect delays 0.5, 1, 2, 4, 8, 10, 10 ... s. After [maxFailures] attempts in a row that never opened
 * (no frame received), the client gives up (likely 401/404/unknown target).
 */
data class TermBackoff(val base: Double = 0.5, val cap: Double = 10.0, val maxFailures: Int = 8) {
    /** Delay before attempt [n] (1-based) of a reconnect run. */
    fun delay(n: Int): Double = min(cap, base * 2.0.pow(max(0, n - 1)))
}

/** Connection state shown on the terminal. */
sealed class TermConnState {
    data object Idle : TermConnState()
    data object Connecting : TermConnState()
    data object Open : TermConnState()
    data class Reconnecting(val attempt: Int, val delay: Double) : TermConnState()
    /** The process ended. Terminal; `start()` again to reattach. */
    data class Exited(val code: Int?) : TermConnState()
    /** Refused, or too many failed attempts. Terminal; `start()` again to retry. */
    data class Failed(val reason: String) : TermConnState()
}
