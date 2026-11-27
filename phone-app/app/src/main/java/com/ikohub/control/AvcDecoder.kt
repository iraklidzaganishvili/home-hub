package com.ikohub.control

import android.media.MediaCodec
import android.media.MediaFormat
import android.os.Build
import android.os.SystemClock
import android.view.Surface
import com.ikohub.VideoSize
import java.io.IOException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull
import okio.ByteString

/** A packet older than this when it reaches the decoder flushes the queue: max(120 ms, 4 frame times). */
internal fun dropAfterUs(fps: Int): Long = maxOf(120_000L, 4_000_000L / operatingRate(fps))

/** A decoded picture older than this is skipped instead of shown: max(80 ms, 3 frame times). */
internal fun renderLateUs(fps: Int): Long = maxOf(80_000L, 3_000_000L / operatingRate(fps))

internal fun operatingRate(fps: Int): Int = if (fps <= 0) 60 else fps.coerceIn(1, 240)

/** Lets a "keyframe" request through at most once per [minGapMs]. */
internal class KeyframeLimiter(private val minGapMs: Long = 1_500) {
    private var last: Long? = null

    fun tryRequest(nowMs: Long): Boolean {
        val previous = last
        if (previous != null && nowMs - previous < minGapMs) return false
        last = nowMs
        return true
    }
}

/** [fps] is the rate the agent streams; [dropped] counts each resync and each picture skipped as late. */
internal class AvcDecoder(private val fps: Int = 60, private val dropped: () -> Unit = {}) {
    private data class Packet(val bytes: ByteString, val receivedUs: Long)
    private val pending = Channel<Packet>(3)
    private var needsSync = true
    private val limiter = KeyframeLimiter()

    @Synchronized
    fun offer(bytes: ByteString, keyframe: () -> Unit) {
        if (needsSync && !hasIdr(bytes)) {
            // Still waiting for a picture to start from: ask again (rate-limited) in case the request was lost
            // or the agent's next IDR is far away (1.8.2 agents send one every 2 s).
            if (limiter.tryRequest(nowUs() / 1000)) keyframe()
            return
        }
        needsSync = false
        val packet = Packet(bytes, nowUs())
        if (pending.trySend(packet).isSuccess) return
        resync(keyframe)
        if (hasIdr(bytes) && pending.trySend(packet).isSuccess) needsSync = false
    }

    @Synchronized
    private fun resync(keyframe: () -> Unit) {
        if (needsSync) return
        needsSync = true
        while (pending.tryReceive().isSuccess) { }
        dropped()
        if (limiter.tryRequest(nowUs() / 1000)) keyframe()
    }

    suspend fun run(
        size: VideoSize,
        surface: Surface,
        keyframe: () -> Unit,
        capturePaused: () -> Boolean,
        rendered: () -> Unit,
    ) {
        val first = pending.receive()
        val headers = decoderHeaders(first.bytes)
        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, size.width, size.height).apply {
            setByteBuffer("csd-0", headers.first)
            setByteBuffer("csd-1", headers.second)
            setInteger(MediaFormat.KEY_PRIORITY, 0)
            setInteger(MediaFormat.KEY_OPERATING_RATE, operatingRate(fps))
            if (Build.VERSION.SDK_INT >= 30) setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
        }
        val codec = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        try {
            codec.configure(format, surface, null, 0)
            codec.start()
            val info = MediaCodec.BufferInfo()
            var waiting: Packet? = first
            var lastOutput = nowUs()
            val renderLate = renderLateUs(fps)
            val dropAfter = dropAfterUs(fps)
            while (true) {
                currentCoroutineContext().ensureActive()
                var output = codec.dequeueOutputBuffer(info, 0)
                while (output >= 0) {
                    lastOutput = nowUs()
                    val draw = info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0 &&
                        lastOutput - info.presentationTimeUs <= renderLate
                    codec.releaseOutputBuffer(output, draw)
                    if (draw) rendered()
                    else if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) dropped()
                    output = codec.dequeueOutputBuffer(info, 0)
                }
                val paused = capturePaused()
                if (paused) lastOutput = nowUs()
                if (nowUs() - lastOutput > 6_000_000) throw IOException("Decoder stopped producing frames.")
                val packet = waiting ?: withTimeoutOrNull(if (paused) 200 else 5) { pending.receive() } ?: continue
                if (nowUs() - packet.receivedUs > dropAfter) {
                    waiting = null
                    resync(keyframe)
                    continue
                }
                val index = codec.dequeueInputBuffer(2_000)
                if (index >= 0) {
                    val data = codec.getInputBuffer(index) ?: throw IOException("Missing decoder input buffer.")
                    val bytes = packet.bytes.asByteBuffer()
                    if (bytes.remaining() > data.remaining()) throw IOException("H.264 picture exceeds decoder input capacity.")
                    data.put(bytes)
                    codec.queueInputBuffer(index, 0, packet.bytes.size, packet.receivedUs, 0)
                    waiting = null
                } else {
                    waiting = packet
                }
            }
        } finally {
            codec.release()
        }
    }

    fun close() { pending.cancel() }

    private fun nowUs() = SystemClock.elapsedRealtimeNanos() / 1000

    private fun decoderHeaders(bytes: ByteString): Pair<java.nio.ByteBuffer, java.nio.ByteBuffer> {
        val starts = (0 until bytes.size - 3).filter { i ->
            bytes[i] == 0.toByte() && bytes[i + 1] == 0.toByte() && bytes[i + 2] == 1.toByte()
        }
        fun header(type: Int): java.nio.ByteBuffer {
            val index = starts.indexOfFirst { bytes[it + 3].toInt() and 31 == type }
            if (index < 0) throw IOException("H.264 keyframe is missing parameter sets.")
            val start = starts[index]
            val end = starts.getOrNull(index + 1) ?: bytes.size
            val buffer = java.nio.ByteBuffer.allocate(end - start + 1)
            buffer.put(0.toByte()).put(bytes.substring(start, end).asByteBuffer()).flip()
            return buffer
        }
        return header(7) to header(8)
    }

    private fun hasIdr(bytes: ByteString): Boolean {
        for (i in 0 until bytes.size - 3) {
            if (bytes[i] == 0.toByte() && bytes[i + 1] == 0.toByte() &&
                bytes[i + 2] == 1.toByte() && bytes[i + 3].toInt() and 31 == 5) return true
        }
        return false
    }
}
