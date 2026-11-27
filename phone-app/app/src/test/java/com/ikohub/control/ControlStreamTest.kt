package com.ikohub.control

import androidx.lifecycle.Lifecycle
import com.ikohub.AutoFps
import com.ikohub.RejectedSettings
import com.ikohub.StreamQuality
import com.ikohub.controlFailure
import com.ikohub.jpegQuery
import com.ikohub.lateWindow
import com.ikohub.streamFps
import com.ikohub.streamWanted
import com.ikohub.videoQuery
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ControlStreamTest {
    @Test
    fun videoQuerySendsTheRealFrameRateNeverZero() {
        assertEquals(mapOf("fps" to "60", "br" to "16", "h" to "1080", "cur" to "1"), videoQuery(StreamQuality()))
        assertEquals("30", videoQuery(StreamQuality(fps = 30))["fps"])
        assertEquals("15", videoQuery(StreamQuality(height = 720, mbps = 8, fps = 15))["fps"])
        assertEquals("720", videoQuery(StreamQuality(height = 720, mbps = 8, fps = 15))["h"])
        // 0 = Auto never reaches the wire; out-of-range values are clamped to what the agent accepts.
        assertEquals("60", videoQuery(StreamQuality(fps = 0))["fps"])
        assertEquals("15", videoQuery(StreamQuality(fps = 5))["fps"])
        assertEquals("60", videoQuery(StreamQuality(fps = 144))["fps"])
    }

    @Test
    fun autoResolvesToTheCurrentAutoStep() {
        assertEquals(60, streamFps(0, auto = 60))
        assertEquals(30, streamFps(0, auto = 30))
        assertEquals(24, streamFps(24, auto = 60))
        assertEquals(15, streamFps(15, auto = 30))
    }

    @Test
    fun jpegFallbackStaysAt24() {
        assertEquals(mapOf("fps" to "24", "q" to "70", "w" to "1920"), jpegQuery(StreamQuality(fps = 60)))
        assertEquals(mapOf("fps" to "24", "q" to "70", "w" to "1280"), jpegQuery(StreamQuality(height = 720, fps = 15)))
    }

    @Test
    fun lateWindowNeedsDropsOrAMuchLowerRenderRate() {
        assertFalse(lateWindow(drops = 0, renderedFps = 59, targetFps = 60))
        assertFalse(lateWindow(drops = 1, renderedFps = 58, targetFps = 60))
        assertTrue(lateWindow(drops = 2, renderedFps = 60, targetFps = 60))
        assertTrue(lateWindow(drops = 0, renderedFps = 30, targetFps = 60))
        // 0 = not measured yet: not late on its own.
        assertFalse(lateWindow(drops = 0, renderedFps = 0, targetFps = 60))
    }

    @Test
    fun autoStepsDownOnlyWhenLatenessPersists() {
        var auto = AutoFps()
        assertEquals(60, auto.fps)
        auto = auto.sample(0, late = true).sample(2_000, late = true)
        assertEquals(60, auto.fps)
        auto = auto.sample(4_000, late = true)
        assertEquals(30, auto.fps)
        // A lone late window between clean ones never steps.
        var flaky = AutoFps()
        for (t in 0 until 40) flaky = flaky.sample(t * 2_000L, late = t % 3 == 0)
        assertEquals(60, flaky.fps)
    }

    @Test
    fun autoStepsAtMostOncePer30SecondsAndStopsAt24() {
        var auto = AutoFps()
        var t = 0L
        fun late(n: Int) = repeat(n) { auto = auto.sample(t, late = true); t += 2_000 }
        late(3)
        assertEquals(30, auto.fps)
        late(10) // 20 s more of drops: still inside the 30 s window
        assertEquals(30, auto.fps)
        late(6)
        assertEquals(24, auto.fps)
        late(40)
        assertEquals(24, auto.fps)
    }

    @Test
    fun autoStepsBackUpAfterAMinuteClean() {
        var auto = AutoFps()
        var t = 0L
        repeat(3) { auto = auto.sample(t, late = true); t += 2_000 }
        assertEquals(30, auto.fps)
        repeat(29) { auto = auto.sample(t, late = false); t += 2_000 } // 58 s clean
        assertEquals(30, auto.fps)
        repeat(2) { auto = auto.sample(t, late = false); t += 2_000 }
        assertEquals(60, auto.fps)
        // A late window resets the clean clock.
        var again = AutoFps(fps = 30, changedAtMs = 0)
        again = again.sample(50_000, late = true).sample(70_000, late = false).sample(100_000, late = false)
        assertEquals(30, again.fps)
        again = again.sample(110_000, late = false)
        assertEquals(60, again.fps)
    }

    @Test
    fun dropThresholdScalesWithFrameRate() {
        assertEquals(120_000L, dropAfterUs(60))
        assertEquals(133_333L, dropAfterUs(30))
        assertEquals(166_666L, dropAfterUs(24))
        assertEquals(266_666L, dropAfterUs(15))
        assertEquals(80_000L, renderLateUs(60))
        assertEquals(200_000L, renderLateUs(15))
        assertEquals(60, operatingRate(60))
        assertEquals(15, operatingRate(15))
        assertEquals(60, operatingRate(0))
    }

    @Test
    fun keyframeRequestsAreRateLimited() {
        val limiter = KeyframeLimiter()
        assertTrue(limiter.tryRequest(10_000))
        assertFalse(limiter.tryRequest(10_100))
        assertFalse(limiter.tryRequest(11_499))
        assertTrue(limiter.tryRequest(11_500))
        assertFalse(limiter.tryRequest(12_000))
        assertTrue(limiter.tryRequest(13_000))
    }

    @Test
    fun streamRunsBetweenStartAndStop() {
        var wanted = false
        wanted = streamWanted(Lifecycle.Event.ON_CREATE, wanted)
        assertFalse(wanted)
        wanted = streamWanted(Lifecycle.Event.ON_START, wanted)
        assertTrue(wanted)
        wanted = streamWanted(Lifecycle.Event.ON_RESUME, wanted)
        assertTrue(wanted)
        // Pause alone (a dialog or the shade over the app) keeps the stream.
        wanted = streamWanted(Lifecycle.Event.ON_PAUSE, wanted)
        assertTrue(wanted)
        wanted = streamWanted(Lifecycle.Event.ON_STOP, wanted)
        assertFalse(wanted)
        wanted = streamWanted(Lifecycle.Event.ON_START, wanted)
        assertTrue(wanted)
        assertFalse(streamWanted(Lifecycle.Event.ON_DESTROY, true))
    }

    /** Review P3: the input socket shares the listener; its 400 is not "the PC refused these stream settings". */
    @Test
    fun only400OnTheVideoSocketIsRejectedSettings() {
        assertTrue(controlFailure(400, streamSettings = true, t = null) is RejectedSettings)
        val input = controlFailure(400, streamSettings = false, t = null)
        assertFalse(input is RejectedSettings)
        assertEquals("PC connection lost.", input.message)
        assertEquals("PC control is in use.", controlFailure(409, streamSettings = false, t = null).message)
        assertEquals("Access denied. Check the API token.", controlFailure(401, streamSettings = true, t = null).message)
    }
}
