package com.ikohub.control

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class TouchMathTest {
    @Test
    fun letterboxedFrameMapsEdgesToScreenEdges() {
        // 16:9 picture in a portrait 1000x2000 canvas: 1000x562.5, centred vertically.
        val frame = fitFrame(1000f, 2000f, 1920f, 1080f)
        assertEquals(0f, frame.left, 0.01f)
        assertEquals(718.75f, frame.top, 0.01f)
        assertNull(toRemote(frame, 500f, 100f))
        assertEquals(0f to 0f, toRemote(frame, 0f, frame.top))
        val (x, y) = toRemote(frame, frame.right, frame.bottom)!!
        assertEquals(1f, x, 1e-4f)
        assertEquals(1f, y, 1e-4f)
        assertEquals(0.5f to 0f, toRemote(frame, 500f, 100f, clamp = true))
    }

    @Test
    fun zoomAndPanAreClampedAndMapped() {
        val frame = fitFrame(1000f, 562.5f, 1920f, 1080f, zoom = 2f, shiftX = 10_000f)
        // Shift is clamped so the picture's left edge sits at the canvas's left edge.
        assertEquals(0f, frame.left, 0.01f)
        assertEquals(2000f, frame.width, 0.01f)
        val (x, y) = toRemote(frame, 500f, 281.25f)!!
        assertEquals(0.25f, x, 1e-4f)
        assertEquals(0.5f, y, 1e-4f)
        assertTrue(fitFrame(0f, 10f, 1f, 1f).isEmpty)
    }

    @Test
    fun trackpadGainIsSmoothAndMonotonic() {
        var previous = trackpadGain(0f)
        var speed = 0f
        while (speed <= 6f) {
            val gain = trackpadGain(speed)
            assertTrue(gain >= previous)
            assertTrue(gain - previous < 0.2f)
            previous = gain
            speed += 0.05f
        }
        assertTrue(trackpadGain(0f) < 0.7f)
        assertTrue(trackpadGain(5f) > 2.4f)
        assertEquals(1f, trackpadScale(1920, 1920f, 1f), 1e-4f)
        assertEquals(1f, trackpadScale(3840, 1920f, 2f), 1e-4f)
    }

    @Test
    fun slopExcessKeepsDirectionAndDropsTheSlop() {
        assertEquals(0f to 0f, beyondSlop(3f, 4f, 8f))
        assertEquals(0f to 0f, beyondSlop(0f, 0f, 0f))
        val (x, y) = beyondSlop(6f, 8f, 8f) // 10 px out, 2 px past the slop
        assertEquals(1.2f, x, 1e-4f)
        assertEquals(1.6f, y, 1e-4f)
        val (nx, ny) = beyondSlop(-10f, 0f, 8f)
        assertEquals(-2f, nx, 1e-4f)
        assertEquals(0f, ny, 1e-4f)
    }

    /** Sends a steady swipe of [dpPerMs] for [ms] at [hz] and returns the total PC pixels moved on x. */
    private fun swipe(dpPerMs: Float, ms: Int, hz: Int, density: Float = 2.75f): Int {
        val motion = TrackpadMotion().apply { begin(dpPerMs) }
        val dt = 1000f / hz
        var total = 0
        repeat(ms * hz / 1000) { total += motion.step(dpPerMs * dt * density, 0f, dt, density, 1.5f).first }
        return total
    }

    @Test
    fun trackpadFeelsTheSameAtEveryTouchRate() {
        for (speed in listOf(0.1f, 0.5f, 1f, 3f)) {
            val at60 = swipe(speed, 300, 60)
            for (hz in listOf(90, 120, 240)) {
                val other = swipe(speed, 300, hz)
                assertTrue("$speed dp/ms: 60 Hz=$at60 vs $hz Hz=$other", abs(other - at60) <= at60 * 0.03f + 2)
            }
        }
        assertTrue(swipe(3f, 300, 120) > swipe(0.1f, 300, 120) * 30 * 2) // fast flicks travel further per dp
    }

    @Test
    fun aNearZeroTimeStepCannotSpikeTheGain() {
        val density = 2.75f
        val motion = TrackpadMotion().apply { begin(0.3f) }
        repeat(20) { motion.step(0.3f * 8f * density, 0f, 8f, density, 1f) }
        val steady = motion.speedDpPerMs
        assertEquals(0.3f, steady, 0.01f)
        // Same timestamp (two events in one millisecond) carrying a whole frame of movement.
        motion.step(0.3f * 8f * density, 0f, 0f, density, 1f)
        assertEquals(steady, motion.speedDpPerMs, 1e-6f)
        // 1 ms later, same movement: the old per-event smoothing jumped to ~1.1 dp/ms here.
        motion.step(0.3f * 8f * density, 0f, 1f, density, 1f)
        assertTrue(motion.speedDpPerMs < steady + 0.15f)
    }

    @Test
    fun slowDragsCarrySubPixelRestAndStartPrecise() {
        val motion = TrackpadMotion().apply { begin(0f) }
        var x = 0
        var y = 0
        // 400 events of 0.25 px each way: every single step rounds to 0 on its own.
        repeat(400) {
            val (dx, dy) = motion.step(0.25f, -0.25f, 8f, 2.75f, 1f)
            assertTrue(abs(dx) <= 1 && abs(dy) <= 1)
            x += dx
            y += dy
        }
        val expected = 400 * 0.25f * trackpadGain(motion.speedDpPerMs)
        assertEquals(expected, x.toFloat(), 1.5f)
        assertEquals(-x, y)
        // Seeded at rest, the first move uses the precise (low) gain, not a jump.
        val fresh = TrackpadMotion().apply { begin(0f) }
        val (first, _) = fresh.step(20f, 0f, 8f, 2.75f, 1f)
        assertTrue(first < 20)
    }

    @Test
    fun wheelKeepsFractionsAndCountsNotches() {
        val wheel = WheelAccumulator()
        wheel.add(0f, 0.6f)
        assertFalse(wheel.pending)
        assertNull(wheel.take())
        repeat(200) { wheel.add(0f, 0.6f) }
        val first = wheel.take()!!
        assertEquals(120, first[1])
        assertEquals(1, first[3])
        wheel.add(0f, -170f)
        val second = wheel.take()!!
        assertEquals(-169, second[1])
        assertEquals(-1, second[3])
        assertEquals(wheelUnits(20f, 20f), 120f, 1e-4f)
    }

    @Test
    fun flingDecaysToAStop() {
        val fling = Fling(0f, 3000f)
        var total = 0f
        var steps = 0
        while (fling.active && steps < 1000) {
            total += fling.step(16f).second
            steps++
        }
        assertFalse(fling.active)
        // Integral of v·e^(-t/τ) = v·τ ≈ 975 units minus the tail cut at MinSpeed.
        assertTrue(total in 900f..980f)
    }

    @Test
    fun pcStateCoversEachSituation() {
        assertEquals(PcState.Checking, pcState(null, false, null, false))
        assertEquals(PcState.Offline, pcState(false, false, null, false))
        assertEquals(PcState.Waking, pcState(false, false, null, false, wakeSentAgoMs = 5_000))
        assertEquals(PcState.Offline, pcState(false, false, null, false, wakeSentAgoMs = WakeWindowMs + 1))
        assertEquals(PcState.Locked, pcState(true, true, "locked", false))
        assertEquals(PcState.DisplayAsleep, pcState(true, true, "waking", false))
        assertEquals(PcState.NoPicture, pcState(true, true, "retrying", false))
        assertEquals(PcState.Reconnecting, pcState(true, false, null, true))
        assertEquals(PcState.Online, pcState(true, true, null, true))
        // First connection, not a lost one; and what a restart sent from here looks like until the picture is back.
        assertEquals(PcState.Checking, pcState(true, false, null, false, seen = false))
        assertEquals(PcState.Leaving, pcState(false, false, null, false, leaving = PowerAction.Restart))
        assertEquals(PcState.Offline, pcState(false, false, null, false, leaving = PowerAction.Sleep))
        assertEquals(PcState.Offline, pcState(false, false, null, false, problem = PcProblem.Unsupported))
        assertEquals(PcState.Busy, pcState(true, false, null, false, problem = PcProblem.Busy))
        // Health briefly unknown but input is still live: trust the live socket.
        assertEquals(PcState.Online, pcState(false, true, null, true))
        assertEquals(500L, backoffMs(0))
        assertEquals(2_000L, backoffMs(2))
        assertEquals(5_000L, backoffMs(30))
    }

    @Test
    fun slowFlingTailNeverBusySpinsTheMotionLoop() {
        // Mirrors ControlConnection.runInput + sendMove with a fake clock: a fling decays below one wheel
        // unit per step long before it stops being active; every loop pass must still wait ~8 ms.
        val pacer = MotionPacer()
        val fling = Fling(0f, 2_000f)
        val wheel = WheelAccumulator()
        var now = 1_000L
        var lastStep = now
        var sendSlots = 0
        var sent = 0
        var passes = 0
        while (fling.active || wheel.pending) {
            assertTrue("loop spun without suspending", ++passes < 10_000)
            val wait = pacer.next(now, queued = false)
            if (wait > 0) { now += wait; continue }
            sendSlots++
            val (fx, fy) = fling.step((now - lastStep).coerceIn(0, 50).toFloat())
            lastStep = now
            wheel.add(fx, fy)
            if (wheel.take() != null) sent++
        }
        assertTrue(sent > 0)
        // One slot per 8 ms at most, even for the empty (sub-unit) sends at the tail.
        assertTrue(sendSlots <= (now - 1_000L) / 8 + 1)
        assertTrue(sendSlots > sent)
    }

    @Test
    fun pacerWaitsWhileQueuedAndAfterAClickPosition() {
        val pacer = MotionPacer()
        assertEquals(0L, pacer.next(100, queued = false))
        assertEquals(8L, pacer.next(100, queued = false))
        assertEquals(4L, pacer.next(200, queued = true))
        assertEquals(0L, pacer.next(200, queued = false))
        pacer.mark(300)
        assertEquals(3L, pacer.next(305, queued = false))
    }
}
