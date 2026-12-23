package com.ikohub.control

import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.min

/** Where the PC picture sits inside the canvas, after letterboxing, zoom and pan. */
internal data class Frame(val left: Float, val top: Float, val width: Float, val height: Float) {
    val isEmpty get() = width <= 0f || height <= 0f
    val right get() = left + width
    val bottom get() = top + height
    val centerX get() = left + width / 2
    val centerY get() = top + height / 2
    // Half-pixel slack: float rounding must not turn the picture's own edge into letterbox.
    fun contains(x: Float, y: Float) = !isEmpty && x >= left - .5f && x <= right + .5f && y >= top - .5f && y <= bottom + .5f
}

internal val EmptyFrame = Frame(0f, 0f, 0f, 0f)

/**
 * Fits a [frameW] x [frameH] picture into a [canvasW] x [canvasH] canvas (letterboxed), scales it by [zoom]
 * around the canvas centre, then shifts it by ([shiftX], [shiftY]) clamped so no empty border shows while zoomed.
 * [covered]: canvas pixels at the bottom hidden by the phone's keyboard; the picture may rise that much further.
 */
internal fun fitFrame(
    canvasW: Float, canvasH: Float, frameW: Float, frameH: Float,
    zoom: Float = 1f, shiftX: Float = 0f, shiftY: Float = 0f, covered: Float = 0f,
): Frame {
    if (canvasW <= 0f || canvasH <= 0f || frameW <= 0f || frameH <= 0f) return EmptyFrame
    val fit = min(canvasW / frameW, canvasH / frameH)
    val w = frameW * fit * zoom
    val h = frameH * fit * zoom
    val maxX = ((w - canvasW) / 2).coerceAtLeast(0f)
    val maxY = ((h - canvasH) / 2).coerceAtLeast(0f)
    val x = (canvasW - w) / 2 + shiftX.coerceIn(-maxX, maxX)
    val hidden = ((canvasH + h) / 2 - maxY - (canvasH - covered)).coerceIn(0f, covered.coerceAtLeast(0f))
    val y = (canvasH - h) / 2 + shiftY.coerceIn(-maxY - hidden, maxY)
    return Frame(x, y, w, h)
}

/** How far [value] must move to be inside [low]..[high]; 0 when it already is. */
internal fun intoRange(value: Float, low: Float, high: Float): Float = when {
    value < low -> low - value
    value > high -> high - value
    else -> 0f
}

/** Canvas point -> 0..1 PC screen coordinates, or null when the point is on the letterbox (unless [clamp]). */
internal fun toRemote(frame: Frame, x: Float, y: Float, clamp: Boolean = false): Pair<Float, Float>? {
    if (frame.isEmpty || (!clamp && !frame.contains(x, y))) return null
    return ((x - frame.left) / frame.width).coerceIn(0f, 1f) to ((y - frame.top) / frame.height).coerceIn(0f, 1f)
}

/**
 * Trackpad pointer gain for a finger speed in dp per millisecond: slow movement stays precise (below 1),
 * fast flicks cross the screen (up to ~2.6). Smooth (logistic) so the cursor never jumps between speeds.
 */
internal fun trackpadGain(speedDpPerMs: Float): Float {
    val speed = speedDpPerMs.coerceIn(0f, 10f)
    return 0.55f + 2.05f / (1f + exp(-4f * (speed - 0.9f)))
}

/** PC pixels per canvas pixel at zoom 1, so a trackpad swipe across the picture crosses about the whole screen. */
internal fun trackpadScale(sourceWidth: Int, fittedWidth: Float, zoom: Float): Float {
    val base = if (fittedWidth > 0f && sourceWidth > 0) (sourceWidth / fittedWidth).coerceIn(0.6f, 3f) else 1f
    return base / zoom.coerceAtLeast(1f)
}

/**
 * The part of a touch-slop-crossing movement ([x], [y], measured from touch-down) that lies beyond [slop].
 * Starting the cursor with just this excess (not the whole crossing event) avoids a small jump on fast starts.
 */
internal fun beyondSlop(x: Float, y: Float, slop: Float): Pair<Float, Float> {
    val distance = hypot(x, y)
    if (distance <= slop || distance == 0f) return 0f to 0f
    val keep = (distance - slop) / distance
    return x * keep to y * keep
}

/**
 * Trackpad motion: finger pixels in, whole PC pixels out.
 *
 * - Finger speed is smoothed over *time* ([smoothingMs]), not per touch event, so 60/90/120/240 Hz screens feel
 *   the same, and an event that arrives a millisecond after the previous one cannot spike the gain.
 * - The speed starts at [begin]'s seed (the average speed while crossing the touch slop), so the first move
 *   after touch-down uses a sensible gain instead of a jump.
 * - The sub-pixel rest is carried between events, so slow drags never stall on integer rounding.
 */
internal class TrackpadMotion(private val smoothingMs: Float = 24f) {
    private var speed = 0f
    private var restX = 0f
    private var restY = 0f

    /** Current smoothed finger speed in dp/ms. */
    val speedDpPerMs get() = speed

    fun begin(seedDpPerMs: Float) {
        speed = if (seedDpPerMs.isFinite()) seedDpPerMs.coerceIn(0f, 10f) else 0f
        restX = 0f
        restY = 0f
    }

    /**
     * [dx], [dy]: finger movement in px over [elapsedMs]; [density]: px per dp; [scale]: PC px per finger px at
     * gain 1. Returns the whole PC pixels to send now (may be 0, 0).
     */
    fun step(dx: Float, dy: Float, elapsedMs: Float, density: Float, scale: Float): Pair<Int, Int> {
        if (elapsedMs > 0f && density > 0f) {
            val instant = (hypot(dx, dy) / density / elapsedMs).coerceAtMost(10f)
            val alpha = 1f - exp(-elapsedMs / smoothingMs)
            speed += (instant - speed) * alpha
        }
        val factor = scale * trackpadGain(speed)
        restX = (restX + dx * factor).coerceIn(-8192f, 8192f)
        restY = (restY + dy * factor).coerceIn(-8192f, 8192f)
        val wholeX = restX.toInt()
        val wholeY = restY.toInt()
        restX -= wholeX
        restY -= wholeY
        return wholeX to wholeY
    }
}

/** Windows wheel units (120 = one notch) for a two-finger pan, natural direction: content follows the fingers. */
internal const val WheelUnitsPerNotch = 120
internal fun wheelUnits(panPx: Float, notchPx: Float): Float = if (notchPx <= 0f) 0f else panPx / notchPx * WheelUnitsPerNotch

/** Accumulates fractional wheel units and also counts whole notches for agents that only know notches. */
internal class WheelAccumulator {
    private var fineX = 0f
    private var fineY = 0f
    private var notchX = 0
    private var notchY = 0

    fun add(x: Float, y: Float) {
        fineX = (fineX + x).coerceIn(-12_000f, 12_000f)
        fineY = (fineY + y).coerceIn(-12_000f, 12_000f)
    }

    val pending get() = fineX.toInt() != 0 || fineY.toInt() != 0

    /** Whole wheel units and whole notches ready to send; keeps the fractional rest. */
    fun take(): IntArray? {
        val wx = fineX.toInt()
        val wy = fineY.toInt()
        if (wx == 0 && wy == 0) return null
        fineX -= wx
        fineY -= wy
        notchX += wx
        notchY += wy
        val nx = notchX / WheelUnitsPerNotch
        val ny = notchY / WheelUnitsPerNotch
        notchX -= nx * WheelUnitsPerNotch
        notchY -= ny * WheelUnitsPerNotch
        return intArrayOf(wx, wy, nx, ny)
    }

    fun clear() {
        fineX = 0f; fineY = 0f; notchX = 0; notchY = 0
    }
}

/** Exponentially decaying two-finger scroll after the fingers lift. Velocities are wheel units per second. */
internal class Fling(var vx: Float = 0f, var vy: Float = 0f) {
    val active get() = vx * vx + vy * vy > MinSpeed * MinSpeed

    /** Advance by [ms]; returns the wheel units travelled in that time. */
    fun step(ms: Float): Pair<Float, Float> {
        if (!active) { vx = 0f; vy = 0f; return 0f to 0f }
        val decay = exp(-ms / TimeConstantMs)
        // Distance = integral of v·e^(-t/τ) over the step.
        val travelled = TimeConstantMs / 1000f * (1f - decay)
        val dx = vx * travelled
        val dy = vy * travelled
        vx *= decay
        vy *= decay
        return dx to dy
    }

    fun stop() { vx = 0f; vy = 0f }

    companion object {
        const val TimeConstantMs = 325f
        const val MinSpeed = 90f
        /** Below this lift-off speed (wheel units per second) no fling starts. */
        const val StartSpeed = 600f
        const val MaxSpeed = 24_000f
    }
}

/**
 * Paces coalesced pointer/wheel sends: at most one per [intervalMs], and never while the socket still has
 * unsent bytes. A slot is used up whenever [next] says "send now", even if the send turns out empty (a
 * slow fling step below one wheel unit), so the motion loop always suspends instead of spinning.
 */
internal class MotionPacer(private val intervalMs: Long = 8, private val queuedWaitMs: Long = 4) {
    private var last = Long.MIN_VALUE / 2

    /** Milliseconds to wait; 0 means send now (and the slot is taken). */
    fun next(now: Long, queued: Boolean): Long {
        if (queued) return queuedWaitMs
        val wait = intervalMs - (now - last)
        if (wait > 0) return wait
        last = now
        return 0
    }

    /** Something was sent outside the loop (a click's position); the next move waits a full interval. */
    fun mark(now: Long) { last = now }
}
