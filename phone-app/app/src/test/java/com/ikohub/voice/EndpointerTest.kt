package com.ikohub.voice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.sin

class EndpointerTest {
    private val rate = 16_000
    private val random = java.util.Random(7)

    /** [ms] of white-ish noise at [noise] RMS plus, when [tone] > 0, a 220 Hz tone of that amplitude (speech stand-in). */
    private fun audio(ms: Int, noise: Double, tone: Double = 0.0): ShortArray {
        val n = rate * ms / 1000
        return ShortArray(n) { i ->
            val v = random.nextGaussian() * noise + tone * sin(2 * PI * 220 * i / rate)
            (v * 32767).coerceIn(-32768.0, 32767.0).toInt().toShort()
        }
    }

    /** Feeds in 100 ms reads, as MicRecorder does; returns (end, ms fed when it ended). */
    private fun run(e: Endpointer, vararg parts: ShortArray): Pair<Endpointer.End?, Int> {
        var fed = 0
        for (p in parts) for (off in 0 until p.size step 1600) {
            val chunk = p.copyOfRange(off, minOf(p.size, off + 1600))
            fed += chunk.size
            e.feed(chunk)?.let { return it to fed * 1000 / rate }
        }
        return null to fed * 1000 / rate
    }

    @Test
    fun endsAfterTheSilenceThatFollowsSpeech() {
        val e = Endpointer()
        // 0.5 s room noise, 3 s of "words" with short pauses, then quiet: ends ~1.3 s into the quiet, not during a pause
        val words = (1..6).flatMap { listOf(audio(400, 0.003, 0.1), audio(100, 0.003)) }.toTypedArray()
        val (end, at) = run(e, audio(500, 0.003), *words, audio(3_000, 0.003))
        assertEquals(Endpointer.End.Silence, end)
        assertTrue(e.heard)
        assertTrue("ended at $at ms", at in 4_700..4_900)
    }

    @Test
    fun aLongPauseUnderTheSilenceLimitDoesNotCutIn() {
        val e = Endpointer()
        val (end, _) = run(e, audio(300, 0.003), audio(1_000, 0.003, 0.1), audio(1_000, 0.003), audio(1_000, 0.003, 0.1))
        assertNull(end)
    }

    @Test
    fun steadyNoiseIsNotSpeech() {
        // loud fan from the first frame, after the mic's digital silence: never "heard", stops as nothing said at 7 s
        val e = Endpointer()
        val (end, at) = run(e, ShortArray(3_200), audio(8_000, 0.02))
        assertEquals(Endpointer.End.NoSpeech, end)
        assertFalse(e.heard)
        assertEquals(7_000, at)
    }
}
