package com.ikohub.voice

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * 16 kHz mono capture for [LocalWhisper] (the rate whisper wants, as pc's `pw-record --rate 16000 --channels 1`).
 * [start] needs RECORD_AUDIO granted; [stop] returns the samples as -1..1 floats. With an [Endpointer] the recording
 * ends by itself when the user stopped talking: [ended] says why (also [end] and the 10-minute cap), [level] feeds a meter.
 */
internal class MicRecorder {
    private var record: AudioRecord? = null
    private var thread: Thread? = null
    @Volatile private var running = false
    private var buf = ShortArray(RATE * 30)
    private var len = 0

    val recording: Boolean get() = running

    private val _ended = MutableStateFlow<Endpointer.End?>(null)
    /** Set once capture ended by itself (or by [end]); [stop] then returns the samples. Null while it runs. */
    val ended: StateFlow<Endpointer.End?> = _ended
    private val _level = MutableStateFlow(0f)
    /** The last 100 ms's loudness, 0..1, while an [Endpointer] runs. */
    val level: StateFlow<Float> = _level

    /** Ends the capture now (the listening card's Stop): [ended] = Stopped; [stop] still returns the samples. */
    fun end() { if (_ended.value == null) _ended.value = Endpointer.End.Stopped; running = false }

    /** False when the mic couldn't be opened (no permission, or another app holds it). */
    @SuppressLint("MissingPermission")
    fun start(endpointer: Endpointer? = null): Boolean {
        if (running) return true
        _ended.value = null
        _level.value = 0f
        val min = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val r = try {
            AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, RATE, AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT, maxOf(min, RATE / 5 * 2))
        } catch (e: Exception) { Log.w(TAG, "AudioRecord", e); return false }
        if (r.state != AudioRecord.STATE_INITIALIZED) { r.release(); return false }
        try { r.startRecording() } catch (e: Exception) { Log.w(TAG, "startRecording", e); r.release(); return false }
        record = r
        len = 0
        running = true
        thread = Thread({
            val chunk = ShortArray(RATE / 10)
            while (running) {
                val n = r.read(chunk, 0, chunk.size)
                if (n <= 0) continue
                synchronized(this) {
                    if (len + n > MAX_SAMPLES) { running = false; _ended.compareAndSet(null, Endpointer.End.Cap); return@synchronized }
                    if (len + n > buf.size) buf = buf.copyOf(minOf(MAX_SAMPLES, maxOf(buf.size * 2, len + n)))
                    System.arraycopy(chunk, 0, buf, len, n)
                    len += n
                }
                if (endpointer != null) {
                    val end = endpointer.feed(chunk, n)
                    _level.value = endpointer.level
                    if (end != null) { _ended.compareAndSet(null, end); running = false }
                }
            }
        }, "mic").apply { start() }
        return true
    }

    /** Stops and returns what was heard. */
    fun stop(): FloatArray {
        finish()
        synchronized(this) {
            val out = FloatArray(len)
            for (i in 0 until len) out[i] = buf[i] / 32768f
            len = 0
            return out
        }
    }

    /** Stops and drops what was heard. */
    fun cancel() { finish(); synchronized(this) { len = 0 } }

    private fun finish() {
        running = false
        thread?.join(500)
        thread = null
        record?.let { runCatching { it.stop() }; it.release() }
        record = null
    }

    companion object {
        private const val TAG = "MicRecorder"
        const val RATE = 16_000
        /** 10 minutes, as pc's DICTATE_MAX. */
        private const val MAX_SAMPLES = RATE * 600
    }
}
