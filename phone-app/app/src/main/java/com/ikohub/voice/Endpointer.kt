package com.ikohub.voice

import kotlin.math.log10
import kotlin.math.sqrt

/**
 * When the user stopped talking, for the side key's on-device listen. Energy only: each 100 ms frame's RMS against a noise
 * floor that is the quietest frame of the last [FLOOR_FRAMES] (so a steady fan or car hum lifts the floor within 5 s,
 * and the pauses between phrases keep it down while he talks). A frame is speech above [ONSET] × floor (and [MIN_RMS]);
 * once [ONSET_FRAMES] such frames in a row were heard, [silenceMs] of frames under [HOLD] × floor ends it. Nothing heard
 * within [noSpeechMs] = [End.NoSpeech]. Whisper's own VAD decides what was really said, so erring late costs ~nothing.
 */
internal class Endpointer(
    rate: Int = MicRecorder.RATE,
    silenceMs: Int = SILENCE_MS,
    noSpeechMs: Int = NO_SPEECH_MS,
) {
    enum class End { Silence, NoSpeech, Stopped, Cap }

    private val frame = rate / 10
    private val silenceFrames = silenceMs / 100
    private val noSpeechFrames = noSpeechMs / 100
    private val recent = FloatArray(FLOOR_FRAMES)
    private var frames = 0
    private var sum = 0.0
    private var count = 0
    private var run = 0
    private var quiet = 0

    /** Speech was heard (and the silence countdown runs). */
    var heard = false; private set
    /** The last frame's loudness, 0..1 (-60..-10 dBFS), for the listening card's meter. */
    var level = 0f; private set

    /** Feeds [n] samples; the end once there is one (then keeps returning it), else null. */
    fun feed(samples: ShortArray, n: Int = samples.size): End? {
        var end: End? = null
        for (i in 0 until n) {
            val s = samples[i] / 32768.0
            sum += s * s
            if (++count == frame) {
                end = end ?: frame(sqrt(sum / count).toFloat())
                sum = 0.0; count = 0
            }
        }
        return end
    }

    private fun frame(rms: Float): End? {
        // Digital silence (the mic's first buffers, a muted mic) is no floor: it would make room noise count as speech.
        recent[frames % FLOOR_FRAMES] = if (rms < DIGITAL_SILENCE) Float.MAX_VALUE else rms
        frames++
        var floor = Float.MAX_VALUE
        for (i in 0 until minOf(frames, FLOOR_FRAMES)) floor = minOf(floor, recent[i])
        level = ((20 * log10(maxOf(rms, 1e-6f)) + 60) / 50).coerceIn(0f, 1f)
        if (!heard) {
            run = if (rms > maxOf(floor * ONSET, MIN_RMS)) run + 1 else 0
            if (run >= ONSET_FRAMES) heard = true
            else if (frames >= noSpeechFrames) return End.NoSpeech
            return null
        }
        quiet = if (rms > maxOf(floor * HOLD, MIN_RMS)) 0 else quiet + 1
        return if (quiet >= silenceFrames) End.Silence else null
    }

    companion object {
        const val SILENCE_MS = 1_300
        const val NO_SPEECH_MS = 7_000
        /** 5 s of 100 ms frames: long enough that a breath group without a real pause doesn't lift the floor to speech. */
        const val FLOOR_FRAMES = 50
        /** -80 dBFS. */
        const val DIGITAL_SILENCE = 1e-4f
        /** Speech starts at +9.5 dB over the floor, and keeps going while over +6 dB. */
        const val ONSET = 3f
        const val HOLD = 2f
        const val ONSET_FRAMES = 2
        /** -48 dBFS: under it nothing counts as speech, however quiet the room. */
        const val MIN_RMS = 0.004f
    }
}
