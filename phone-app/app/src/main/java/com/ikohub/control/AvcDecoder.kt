package com.ikohub.control

import android.media.MediaCodec
import android.media.MediaFormat
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.os.Process
import android.os.SystemClock
import android.view.Surface
import com.ikohub.VideoSize
import java.io.IOException
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import okio.ByteString

/** A packet older than this when it reaches the decoder flushes the queue: max(120 ms, 4 frame times). */
internal fun dropAfterUs(fps: Int): Long = maxOf(120_000L, 4_000_000L / operatingRate(fps))

/** A decoded picture older than this counts as late: max(80 ms, 3 frame times). */
internal fun renderLateUs(fps: Int): Long = maxOf(80_000L, 3_000_000L / operatingRate(fps))

internal fun operatingRate(fps: Int): Int = if (fps <= 0) 60 else fps.coerceIn(1, 240)

/** The rate asked of the decoder: twice the stream's, so a picture is ready in half a frame time. */
internal fun decodeRate(fps: Int): Int = (operatingRate(fps) * 2).coerceIn(120, 240)

/** This many pictures went in with none coming out before the decoder counts as stuck. */
private const val StuckPackets = 8

/** The hardware H.264 decoder that promises low latency, if the phone has one. */
private val lowLatencyDecoder: String? by lazy {
    try {
        MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.firstOrNull { info ->
            !info.isEncoder && info.isHardwareAccelerated && MediaFormat.MIMETYPE_VIDEO_AVC in info.supportedTypes &&
                info.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_AVC).isFeatureSupported(MediaCodecInfo.CodecCapabilities.FEATURE_LowLatency)
        }?.name
    } catch (_: Exception) { null }
}

/** Lets a "keyframe" request through at most once per [minGapMs]. */
internal class KeyframeLimiter(private val minGapMs: Long = 1_500) {
    private var last: Long? = null

    @Synchronized fun tryRequest(nowMs: Long): Boolean {
        val previous = last
        if (previous != null && nowMs - previous < minGapMs) return false
        last = nowMs
        return true
    }
}

/** [fps] is the rate the agent streams; [dropped] counts each resync and each picture shown late. */
internal class AvcDecoder(private val fps: Int = 60, private val dropped: () -> Unit = {}) {
    private data class Packet(val bytes: ByteString, val receivedUs: Long)
    private val pending = Channel<Packet>(3)
    @Volatile private var needsSync = true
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

    /**
     * Decodes onto [surface] until cancelled. Two loops share the codec: one feeds packets the moment they arrive, the
     * other waits on finished pictures and shows each at once, so neither waits for the other.
     */
    suspend fun run(size: VideoSize, surface: Surface, keyframe: () -> Unit, rendered: () -> Unit) {
        val first = pending.receive()
        val codec = open(size, surface, decoderHeaders(first.bytes))
        try {
            coroutineScope {
                val fed = AtomicInteger()
                val lastOutput = AtomicLong(nowUs())
                val screen = launch(Dispatchers.IO) { show(codec, { isActive }, fed, lastOutput, rendered) }
                try { feed(codec, first, keyframe, fed, lastOutput) } finally { screen.cancel() }
            }
        } finally {
            codec.release()
        }
    }

    private suspend fun feed(codec: MediaCodec, first: Packet, keyframe: () -> Unit, fed: AtomicInteger, lastOutput: AtomicLong): Nothing {
        var waiting: Packet? = first
        val dropAfter = dropAfterUs(fps)
        while (true) {
            currentCoroutineContext().ensureActive()
            // A still PC may send nothing for minutes; only pictures that go in and never come out are a fault.
            if (fed.get() >= StuckPackets && nowUs() - lastOutput.get() > 6_000_000) throw IOException("Decoder stopped producing frames.")
            val packet = waiting ?: withTimeoutOrNull(250) { pending.receive() }
            if (packet == null) {
                // After a resync the keyframe request may have been held back; on a still screen nothing else would ask again.
                if (needsSync && limiter.tryRequest(nowUs() / 1000)) keyframe()
                continue
            }
            if (nowUs() - packet.receivedUs > dropAfter && packet !== first) {
                waiting = null
                resync(keyframe)
                continue
            }
            val index = codec.dequeueInputBuffer(10_000)
            if (index < 0) { waiting = packet; continue }
            val data = codec.getInputBuffer(index) ?: throw IOException("Missing decoder input buffer.")
            val bytes = packet.bytes.asByteBuffer()
            if (bytes.remaining() > data.remaining()) throw IOException("H.264 picture exceeds decoder input capacity.")
            data.put(bytes)
            if (fed.getAndIncrement() == 0) lastOutput.set(nowUs())
            codec.queueInputBuffer(index, 0, packet.bytes.size, packet.receivedUs, 0)
            waiting = null
        }
    }

    private fun show(codec: MediaCodec, active: () -> Boolean, fed: AtomicInteger, lastOutput: AtomicLong, rendered: () -> Unit) {
        val thread = Process.myTid()
        val priority = Process.getThreadPriority(thread)
        Process.setThreadPriority(Process.THREAD_PRIORITY_DISPLAY)
        try {
            val info = MediaCodec.BufferInfo()
            val renderLate = renderLateUs(fps)
            while (active()) {
                var index = codec.dequeueOutputBuffer(info, 8_000)
                if (index < 0) continue
                var madeUs = info.presentationTimeUs
                while (true) {
                    // Two finished at once: only the newer one is worth showing, the older would delay it by a frame.
                    val next = codec.dequeueOutputBuffer(info, 0)
                    if (next < 0) break
                    codec.releaseOutputBuffer(index, false)
                    index = next
                    madeUs = info.presentationTimeUs
                }
                fed.set(0)
                val now = nowUs()
                lastOutput.set(now)
                // The newest picture is shown even when late (the PC may send no other for a while); Auto fps hears of it.
                codec.releaseOutputBuffer(index, true)
                if (now - madeUs > renderLate) dropped()
                rendered()
            }
        } finally {
            Process.setThreadPriority(priority)
        }
    }

    private fun open(size: VideoSize, surface: Surface, headers: Pair<ByteBuffer, ByteBuffer>): MediaCodec {
        val name = lowLatencyDecoder
        // Tuned first; a decoder that refuses the extra settings gets the plain ones.
        for (tuned in listOf(true, false)) {
            val codec = if (tuned && name != null) MediaCodec.createByCodecName(name)
                else MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            try {
                codec.configure(format(size, headers, tuned), surface, null, 0)
                codec.start()
                return codec
            } catch (error: Exception) {
                codec.release()
                if (!tuned) throw error
            }
        }
        throw IOException("H.264 decoder unavailable.")
    }

    private fun format(size: VideoSize, headers: Pair<ByteBuffer, ByteBuffer>, tuned: Boolean): MediaFormat =
        MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, size.width, size.height).apply {
            setByteBuffer("csd-0", headers.first.duplicate())
            setByteBuffer("csd-1", headers.second.duplicate())
            setInteger(MediaFormat.KEY_PRIORITY, 0)
            setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
            // The rate the hardware clocks itself for: above the stream's own, or each picture may take a whole frame time.
            setInteger(MediaFormat.KEY_OPERATING_RATE, if (tuned) decodeRate(fps) else operatingRate(fps))
            if (tuned) {
                // Qualcomm's and Samsung's own switches for "hand every picture out at once"; unknown keys are ignored.
                setInteger("vendor.qti-ext-dec-low-latency.enable", 1)
                setInteger("vendor.qti-ext-dec-picture-order.enable", 1)
                setInteger("vendor.rtc-ext-dec-low-latency.enable", 1)
            }
        }

    fun close() { pending.cancel() }

    private fun nowUs() = SystemClock.elapsedRealtimeNanos() / 1000

    private fun decoderHeaders(bytes: ByteString): Pair<ByteBuffer, ByteBuffer> {
        val starts = (0 until bytes.size - 3).filter { i ->
            bytes[i] == 0.toByte() && bytes[i + 1] == 0.toByte() && bytes[i + 2] == 1.toByte()
        }
        fun header(type: Int): ByteBuffer {
            val index = starts.indexOfFirst { bytes[it + 3].toInt() and 31 == type }
            if (index < 0) throw IOException("H.264 keyframe is missing parameter sets.")
            val start = starts[index]
            val end = starts.getOrNull(index + 1) ?: bytes.size
            val buffer = ByteBuffer.allocate(end - start + 1)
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
