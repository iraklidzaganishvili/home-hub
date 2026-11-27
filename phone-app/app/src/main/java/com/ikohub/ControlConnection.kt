package com.ikohub

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.SystemClock
import android.view.Surface
import androidx.lifecycle.Lifecycle
import com.ikohub.control.AvcDecoder
import com.ikohub.control.Fling
import com.ikohub.control.MotionPacer
import com.ikohub.control.CursorFeed
import com.ikohub.control.WheelAccumulator
import java.io.IOException
import java.net.InetAddress
import java.net.Socket
import java.util.concurrent.atomic.AtomicInteger
import javax.net.SocketFactory
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONObject

/** [fps] is the user's choice: 15, 24, 30, 60, or [AutoFps.CHOICE] (0) = Auto. */
internal data class StreamQuality(val height: Int = 1080, val mbps: Int = 16, val jpeg: Boolean = false, val fps: Int = AutoFps.CHOICE)

internal val FpsChoices = listOf(15, 24, 30, 60)

/** The frame rate to stream: the user's choice, or the current Auto step; always 15..60, never 0. */
internal fun streamFps(choice: Int, auto: Int = 60): Int = (if (choice <= 0) auto else choice).coerceIn(15, 60)

/** Query of the H.264 socket. cur=1: the agent leaves the cursor out of the frames and sends its position
 *  instead (older agents ignore it and keep drawing it into the picture, with no cursor messages). */
internal fun videoQuery(quality: StreamQuality): Map<String, String> = mapOf(
    "fps" to streamFps(quality.fps).toString(), "br" to quality.mbps.toString(),
    "h" to quality.height.toString(), "cur" to "1")

/** The JPEG fallback always runs at 24 fps. */
internal fun jpegQuery(quality: StreamQuality): Map<String, String> =
    mapOf("fps" to "24", "q" to "70", "w" to if (quality.height == 720) "1280" else "1920")

/** One ~2 s sample is "late" when frames were dropped or far fewer were shown than the stream sends. */
internal fun lateWindow(drops: Int, renderedFps: Int, targetFps: Int): Boolean =
    drops >= 2 || renderedFps in 1 until targetFps * 6 / 10

/**
 * Auto frame rate: starts at 60 and steps 60 -> 30 -> 24 when late samples persist (the caller reconnects at
 * the new rate), at most one step per 30 s, and back up a step after 60 s without a late sample.
 */
internal data class AutoFps(
    val fps: Int = STEPS.first(),
    val changedAtMs: Long? = null,
    val cleanSinceMs: Long = 0,
    val lateScore: Int = 0,
) {
    fun sample(nowMs: Long, late: Boolean): AutoFps {
        val canStep = changedAtMs == null || nowMs - changedAtMs >= STEP_GAP_MS
        val index = STEPS.indexOf(fps).takeIf { it >= 0 } ?: 0
        if (late) {
            val score = lateScore + 1
            if (score >= LATE_SAMPLES && canStep && index < STEPS.lastIndex) {
                return AutoFps(STEPS[index + 1], nowMs, nowMs, 0)
            }
            return copy(cleanSinceMs = nowMs, lateScore = score)
        }
        if (nowMs - cleanSinceMs >= CLEAN_UP_MS && canStep && index > 0) {
            return AutoFps(STEPS[index - 1], nowMs, nowMs, 0)
        }
        return copy(lateScore = (lateScore - 1).coerceAtLeast(0))
    }

    companion object {
        const val CHOICE = 0
        const val SAMPLE_MS = 2_000L
        val STEPS = listOf(60, 30, 24)
        private const val LATE_SAMPLES = 3
        private const val STEP_GAP_MS = 30_000L
        private const val CLEAN_UP_MS = 60_000L
    }
}

/** The stream runs from ON_START to ON_STOP (app backgrounded, closed, screen off); pause alone keeps it. */
internal fun streamWanted(event: Lifecycle.Event, current: Boolean): Boolean = when (event) {
    Lifecycle.Event.ON_START, Lifecycle.Event.ON_RESUME -> true
    Lifecycle.Event.ON_STOP, Lifecycle.Event.ON_DESTROY -> false
    else -> current
}

/**
 * Why a control socket failed, from its HTTP [code]. A 400 is [RejectedSettings] only on a socket that sent stream
 * settings ([streamSettings]); on the input socket it is a plain connection error.
 */
internal fun controlFailure(code: Int?, streamSettings: Boolean, t: Throwable?): IOException {
    if (code == 400 && streamSettings) return RejectedSettings(t)
    val reason = when (code) {
        401, 403 -> "Access denied. Check the API token."
        409 -> "PC control is in use."
        else -> "PC connection lost."
    }
    return IOException(reason, t)
}

/** The agent turned the stream settings down (HTTP 400): a 1.8.2 agent only takes 24..60 fps. */
internal class RejectedSettings(cause: Throwable?) : IOException("The PC refused these stream settings.", cause)
internal data class VideoSize(val width: Int, val height: Int, val sourceWidth: Int, val sourceHeight: Int = height)
internal data class VideoState(
    val size: VideoSize? = null,
    val fps: Int = 0,
    /** The frame rate the agent says it streams (its metadata "fps"); 0 = not known yet. */
    val streamFps: Int = 0,
    val jpeg: Boolean = false,
    val showingFrame: Boolean = false,
    val status: String? = null,
    /** The agent's status code ("locked", "waking", "retrying") while [status] is shown. */
    val statusCode: String? = null,
)

internal class ControlConnection(private val api: HubApi) {
    private val frame = MutableStateFlow<Bitmap?>(null)
    private val video = MutableStateFlow(VideoState())
    private val cursors = CursorFeed()
    private val videoLock = Mutex()
    private val inputOnline = MutableStateFlow(false)
    private val drops = AtomicInteger()
    private val ping = MutableStateFlow<Int?>(null)
    private val motion = Channel<Unit>(Channel.CONFLATED)
    private var absolute: String? = null
    private var dx = 0
    private var dy = 0
    private var dragging = false
    private val pacer = MotionPacer()
    private val wheel = WheelAccumulator()
    private val fling = Fling()
    private var lastFlingStep = 0L
    private var input: WebSocket? = null

    val frames = frame.asStateFlow()
    val videoState = video.asStateFlow()
    /** The PC cursor to draw over the H.264 picture; null = hidden, or an older agent that draws it into the frames. */
    val cursor = cursors.cursor
    val inputReady = inputOnline.asStateFlow()
    val inputRtt = ping.asStateFlow()
    /** Frames the H.264 decoder dropped or showed too late, since this connection was made (feeds Auto fps). */
    fun droppedFrames(): Int = drops.get()

    // These methods and runInput share the UI dispatcher.
    fun send(event: String): Boolean {
        val socket = input ?: return false
        return event.toByteArray().size <= 8192 && socket.queueSize() < 16_384 && socket.send(event)
    }

    fun moveBy(x: Int, y: Int) {
        if (input == null) return
        dx = (dx + x).coerceIn(-8192, 8192)
        dy = (dy + y).coerceIn(-8192, 8192)
        motion.trySend(Unit)
    }

    fun moveTo(position: String) {
        if (input == null) return
        absolute = position
        motion.trySend(Unit)
    }

    /** Two-finger scroll in Windows wheel units (120 = one notch), coalesced with pointer motion. */
    fun scrollBy(x: Float, y: Float) {
        if (input == null) return
        fling.stop()
        wheel.add(x, y)
        motion.trySend(Unit)
    }

    /** Keep scrolling after the fingers lift; velocities in wheel units per second. */
    fun fling(vx: Float, vy: Float) {
        if (input == null) return
        val speed = kotlin.math.sqrt(vx * vx + vy * vy)
        if (speed < Fling.StartSpeed) return
        val limit = if (speed > Fling.MaxSpeed) Fling.MaxSpeed / speed else 1f
        fling.vx = vx * limit
        fling.vy = vy * limit
        lastFlingStep = SystemClock.elapsedRealtime()
        motion.trySend(Unit)
    }

    fun stopFling() {
        fling.stop()
    }

    private val hasMotion get() = absolute != null || dx != 0 || dy != 0 || wheel.pending || fling.active

    private fun sendMove() {
        if (fling.active) {
            val now = SystemClock.elapsedRealtime()
            val (fx, fy) = fling.step((now - lastFlingStep).coerceIn(0, 50).toFloat())
            lastFlingStep = now
            wheel.add(fx, fy)
        }
        val move = absolute ?: if (dx != 0 || dy != 0) InputEvent.rel(dx, dy) else null
        val scroll = wheel.take()?.let { wheelEvent(it[0], it[1], it[2], it[3]) }
        absolute = null
        dx = 0
        dy = 0
        if (move == null && scroll == null) return
        if ((move != null && !send(move)) || (scroll != null && !send(scroll))) input?.cancel()
    }

    private fun clearMove() {
        absolute = null
        dx = 0
        dy = 0
        wheel.clear()
        fling.stop()
    }

    fun sendButton(event: String, position: String? = null): Boolean {
        if (position != null) {
            clearMove()
            if (!send(position)) return false
            pacer.mark(SystemClock.elapsedRealtime())
        } else if (absolute != null || dx != 0 || dy != 0) {
            // A button must land where the cursor was last moved, so flush the coalesced move first.
            sendMove()
        }
        return send(event)
    }

    fun doubleClick(position: String? = null): Boolean =
        sendButton(JSONObject().put("t", "dbl").put("b", MouseButton.Left.code).toString(), position)

    fun beginDrag(position: String?): Boolean {
        dragging = sendButton(InputEvent.down(MouseButton.Left), position)
        return dragging
    }

    fun endDrag() {
        if (!dragging) return
        if (!sendButton(InputEvent.up(MouseButton.Left))) input?.cancel()
        dragging = false
    }

    suspend fun runInput(): Nothing = coroutineScope {
        val opened = CompletableDeferred<Unit>()
        val failure = CompletableDeferred<IOException>()
        val request = api.pc("control", "input").build()
        val socket = inputClient.newWebSocket(request, object : ConnectionListener(failure, streamSettings = false) {
            override fun onOpen(webSocket: WebSocket, response: Response) { opened.complete(Unit) }

            override fun onMessage(webSocket: WebSocket, text: String) {
                val message = attempt { JSONObject(text) }.getOrNull() ?: return
                if (message.optString("t") == "pong") {
                    val rtt = SystemClock.elapsedRealtime() - message.optLong("id", -10_001)
                    if (rtt in 0..10_000) ping.value = rtt.toInt()
                }
            }
        })
        try {
            launch {
                if (withTimeoutOrNull(5_000) { opened.await() } == null) {
                    failure.complete(IOException("PC input timed out."))
                    return@launch
                }
                input = socket
                inputOnline.value = true
                while (true) {
                    send("""{"t":"ping","id":${SystemClock.elapsedRealtime()}}""")
                    delay(2_000)
                }
            }
            launch {
                // At most one move (and one wheel event) per ~8 ms, and never while the socket still has
                // unsent bytes: the newest position replaces older ones instead of queueing behind them.
                for (signal in motion) {
                    while (input === socket && hasMotion) {
                        // pacer.next() takes the slot even when sendMove() ends up sending nothing
                        // (a slow fling step under one wheel unit), so this loop always suspends.
                        val wait = pacer.next(SystemClock.elapsedRealtime(), socket.queueSize() > 0)
                        if (wait > 0) delay(wait) else sendMove()
                    }
                }
            }
            throw failure.await()
        } finally {
            endDrag()
            input = null
            socket.cancel()
            clearMove()
            inputOnline.value = false
            ping.value = null
        }
    }

    suspend fun runVideo(quality: StreamQuality, surface: Surface): Unit = videoLock.withLock {
        try {
            if (!quality.jpeg) {
                val result = attempt { videoSocket(quality, surface, jpeg = false) }
                if (result.exceptionOrNull() is RejectedSettings && streamFps(quality.fps) < 24) {
                    // An older agent: keep H.264 at its lowest rate instead of falling back to JPEG.
                    attempt { videoSocket(quality.copy(fps = 24), surface, jpeg = false) }
                }
                delay(250)
            }
            videoSocket(quality, surface, jpeg = true)
        } finally {
            frame.value = null
            video.value = VideoState()
        }
    }

    private class VideoStream(val size: VideoSize, val decoder: AvcDecoder?)

    private suspend fun videoSocket(
        quality: StreamQuality,
        surface: Surface,
        jpeg: Boolean,
    ): Unit =
        withContext(Dispatchers.Default) {
            video.value = VideoState(jpeg = jpeg)
            val cursorSocket = cursors.open()
            val streams = MutableStateFlow<VideoStream?>(null)
            val failure = CompletableDeferred<IOException>()
            val bitmaps = Channel<Pair<VideoStream, ByteString>>(Channel.CONFLATED)
            val fps = streamFps(quality.fps)
            val request = (if (jpeg) api.pc("control", "stream", query = jpegQuery(quality))
                else api.pc("control", "video", query = videoQuery(quality))).build()

            val socket = HubApi.client.newWebSocket(request, object : ConnectionListener(failure) {
                override fun onMessage(webSocket: WebSocket, text: String) {
                    val dimensions = attempt { JSONObject(text) }.getOrNull()
                    if (dimensions != null && cursors.offer(cursorSocket, dimensions)) return
                    if (dimensions?.has("status") == true) {
                        val message = dimensions.optString("message").take(160)
                        if (message.isNotBlank()) {
                            frame.value = null
                            val code = dimensions.optString("status").take(32).ifBlank { null }
                            video.update { it.copy(status = message, statusCode = code, showingFrame = false, fps = 0) }
                        }
                        return
                    }
                    val w = dimensions?.optInt("w") ?: 0
                    val h = dimensions?.optInt("h") ?: 0
                    if (w <= 0 || h <= 0 || (!jpeg && dimensions?.optString("codec") != "h264")) {
                        failure.complete(IOException("Invalid PC video metadata."))
                        return
                    }
                    val size = VideoSize(w, h, dimensions?.optInt("source_w", w) ?: w, dimensions?.optInt("source_h", h) ?: h)
                    if (size != streams.value?.size) {
                        val old = streams.value
                        frame.value = null
                        val sent = dimensions?.optInt("fps", 0)?.takeIf { it in 1..240 } ?: if (jpeg) 24 else fps
                        video.update { it.copy(size = size, showingFrame = false, fps = 0, streamFps = sent) }
                        streams.value = VideoStream(size, if (jpeg) null else AvcDecoder(sent) { drops.incrementAndGet() })
                        old?.decoder?.close()
                    }
                }

                override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                    val stream = streams.value ?: return
                    if (video.value.status != null) video.update { it.copy(status = null, statusCode = null) }
                    if (stream.decoder == null) bitmaps.trySend(stream to bytes)
                    else stream.decoder.offer(bytes) { webSocket.send("keyframe") }
                }
            })
            try {
                val meter = FrameRate { fps ->
                    video.update { if (it.status == null) it.copy(fps = fps) else it }
                }
                fun rendered() {
                    if (video.value.status != null) return
                    video.update { if (it.status == null && !it.showingFrame) it.copy(showingFrame = true) else it }
                    meter.frame()
                }
                if (jpeg) {
                    launch {
                        for ((stream, packet) in bitmaps) {
                            if (stream === streams.value && video.value.status == null) {
                                val data = packet.toByteArray()
                                BitmapFactory.decodeByteArray(data, 0, data.size)?.let {
                                    if (stream === streams.value && video.value.status == null) {
                                        frame.value = it
                                        rendered()
                                    }
                                }
                            }
                        }
                    }
                } else {
                    launch {
                        streams.filterNotNull().collectLatest { stream ->
                            try {
                                stream.decoder?.run(
                                    stream.size, surface, { socket.send("keyframe") },
                                    { video.value.status != null },
                                    { if (stream === streams.value) rendered() },
                                )
                            } catch (error: Exception) {
                                if (error is kotlinx.coroutines.CancellationException) throw error
                                if (stream === streams.value) {
                                    failure.complete(IOException("H.264 decoder unavailable.", error))
                                }
                            }
                        }
                    }
                }
                launch {
                    delay(7_000)
                    val state = video.value
                    if (state.status == null && (state.size == null || !jpeg && !state.showingFrame)) {
                        failure.complete(IOException("PC video timed out."))
                    }
                }
                throw failure.await()
            } finally {
                cursors.close(cursorSocket)
                socket.cancel()
                bitmaps.cancel()
                streams.value?.decoder?.close()
            }
        }

    private class FrameRate(private val update: (Int) -> Unit) {
        private var start = SystemClock.elapsedRealtime()
        private var frames = 0
        fun frame() {
            frames++
            val now = SystemClock.elapsedRealtime()
            val elapsed = now - start
            if (elapsed >= 1_000) {
                update((1000 * frames / elapsed).toInt())
                frames = 0
                start = now
            }
        }
    }

    /** [streamSettings]: this socket carries stream settings (video), so a 400 means they were refused; the input socket has none. */
    private open class ConnectionListener(private val failure: CompletableDeferred<IOException>,
                                          private val streamSettings: Boolean = true) : WebSocketListener() {
        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            webSocket.close(1000, null)
            failure.complete(IOException("The PC closed the connection."))
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            failure.complete(controlFailure(response?.code, streamSettings, t))
        }
    }

    private companion object {
        /** New agents read the fine wheel units (wx/wy); older ones only the whole notches (dx/dy). */
        fun wheelEvent(wx: Int, wy: Int, notchX: Int, notchY: Int): String =
            JSONObject().put("t", "scroll").put("dx", notchX).put("dy", notchY).put("wx", wx).put("wy", wy).toString()

        val inputClient = HubApi.client.newBuilder().socketFactory(object : SocketFactory() {
            private val delegate = getDefault()
            private fun Socket.noDelay() = apply { tcpNoDelay = true }
            override fun createSocket() = delegate.createSocket().noDelay()
            override fun createSocket(host: String, port: Int) = delegate.createSocket(host, port).noDelay()
            override fun createSocket(host: InetAddress, port: Int) = delegate.createSocket(host, port).noDelay()
            override fun createSocket(host: String, port: Int, local: InetAddress, localPort: Int) =
                delegate.createSocket(host, port, local, localPort).noDelay()
            override fun createSocket(host: InetAddress, port: Int, local: InetAddress, localPort: Int) =
                delegate.createSocket(host, port, local, localPort).noDelay()
        }).build()
    }
}
