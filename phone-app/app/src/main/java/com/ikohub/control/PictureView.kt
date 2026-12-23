package com.ikohub.control

import androidx.compose.animation.core.Animatable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.unit.IntSize
import com.ikohub.ui.kit.HubMotion
import kotlin.math.abs
import kotlin.math.exp

/** The picture on screen: its own size, the PC screen it shows, and whether it came as JPEGs. */
internal data class PcPicture(val width: Int, val height: Int, val sourceWidth: Int, val sourceHeight: Int, val jpeg: Boolean = false)

/**
 * How the phone looks at the PC's picture: zoom and pan. Every read of [zoom] and [shift] belongs in the draw or layer
 * phase (through [frame]), so a pinch or a moving cursor never recomposes anything; composition may read only [zoomed].
 */
@Stable
internal class PictureView {
    var zoom by mutableFloatStateOf(1f)
        private set
    var shift by mutableStateOf(Offset.Zero)
        private set
    var viewport by mutableStateOf(IntSize.Zero)
    var picture by mutableStateOf<PcPicture?>(null)
    /** Canvas pixels at the bottom hidden by the keys and the phone's keyboard (landscape typing). */
    var coveredBottom by mutableFloatStateOf(0f)
    val zoomed by derivedStateOf { zoom > 1.02f }
    /** Fingers are moving the view: the cursor follower keeps its hands off. */
    var touching = false
    /** The touchpad's own left button is held, so taps on the pad must not press it again. */
    var buttonHeld = false

    fun frame(z: Float = zoom, s: Offset = shift): Frame {
        val p = picture ?: return EmptyFrame
        return fitFrame(viewport.width.toFloat(), viewport.height.toFloat(), p.width.toFloat(), p.height.toFloat(), z, s.x, s.y, coveredBottom)
    }

    /** Width of the whole picture at zoom 1, for the touchpad's speed. */
    val fittedWidth: Float get() = frame(1f, Offset.Zero).width

    /** Shows [z] and [s], held inside the picture's edges: the stored shift is always one that can be seen. */
    fun place(z: Float, s: Offset) {
        val next = z.coerceIn(1f, MaxZoom)
        val rect = frame(next, s)
        zoom = next
        shift = if (rect.isEmpty) Offset.Zero else Offset(rect.centerX - viewport.width / 2f, rect.centerY - viewport.height / 2f)
    }

    /** One pinch step: the point under the fingers stays under them. */
    fun transform(centroid: Offset, pan: Offset, factor: Float) {
        if (!centroid.x.isFinite() || !centroid.y.isFinite() || !factor.isFinite()) return
        val next = (zoom * factor).coerceIn(1f, MaxZoom)
        place(next, shiftAbout(centroid, next) + pan)
    }

    private fun shiftAbout(point: Offset, next: Float): Offset {
        val focus = point - Offset(viewport.width / 2f, viewport.height / 2f)
        return focus - (focus - shift) * (next / zoom)
    }

    /** Moves the view; false when it is already at that edge. */
    fun panBy(delta: Offset): Boolean {
        val before = shift
        place(zoom, shift + delta)
        return shift != before
    }

    /** In to [at], or back out to the whole picture. */
    suspend fun toggleZoom(at: Offset = Offset(viewport.width / 2f, viewport.height / 2f)) {
        val fromZoom = zoom
        val fromShift = shift
        val toZoom = if (fromZoom > 1.02f) 1f else StepZoom
        val toShift = if (toZoom == 1f) Offset.Zero else shiftAbout(at, toZoom)
        Animatable(0f).animateTo(1f, HubMotion.move()) {
            place(fromZoom + (toZoom - fromZoom) * value, fromShift + (toShift - fromShift) * value)
        }
        place(toZoom, toShift)
    }

    /** Keeps gliding after a one-finger pan; [velocity] in px per second. */
    suspend fun glide(velocity: Offset) {
        var v = velocity
        var last = withFrameNanos { it }
        while (v.getDistance() > 40f) {
            val now = withFrameNanos { it }
            val dt = ((now - last) / 1e9f).coerceIn(0f, .05f)
            last = now
            if (!panBy(v * dt)) return
            v *= exp(-dt / .32f)
        }
    }

    /** The PC cursor on the canvas, or null when it can't be placed. */
    fun cursorPoint(cursor: RemoteCursor?): Offset? {
        val p = picture ?: return null
        val (x, y) = cursorAnchor(frame(), cursor ?: return null, p.sourceWidth, p.sourceHeight) ?: return null
        return Offset(x, y)
    }

    /** Eases the view until [cursor] is inside the comfortable middle part of what can be seen. */
    suspend fun follow(cursor: RemoteCursor) {
        var last = withFrameNanos { it }
        while (!touching) {
            val point = cursorPoint(cursor) ?: return
            val seen = viewport.height - coveredBottom
            val need = Offset(
                intoRange(point.x, viewport.width * .2f, viewport.width * .8f),
                intoRange(point.y, seen * .24f, seen * .76f))
            if (abs(need.x) < .5f && abs(need.y) < .5f) return
            val now = withFrameNanos { it }
            val ease = 1f - exp(-((now - last) / 1e6f).coerceIn(1f, 50f) / 55f)
            last = now
            if (!panBy(need * ease)) return
        }
    }

    companion object {
        const val MaxZoom = 5f
        const val StepZoom = 2.4f
    }
}
