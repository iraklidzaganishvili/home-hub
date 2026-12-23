package com.ikohub.control

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculateCentroidSize
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.hapticfeedback.HapticFeedback
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.PointerEvent
import androidx.compose.ui.input.pointer.PointerInputScope
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.unit.dp
import com.ikohub.InputEvent
import com.ikohub.MouseButton
import kotlin.math.abs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** What the phone may do to the PC's mouse. [com.ikohub.ControlConnection] is the real one. */
internal interface RemotePointer {
    fun moveBy(x: Int, y: Int)
    fun moveTo(position: String)
    fun scrollBy(x: Float, y: Float)
    fun fling(vx: Float, vy: Float)
    fun stopFling()
    fun sendButton(event: String, position: String? = null): Boolean
    /** Presses the left button and keeps it down until [endDrag]; let go by itself when the connection ends. */
    fun beginDrag(position: String?): Boolean
    fun endDrag()
}

/** What a finger on a surface means. */
internal enum class TouchRole {
    /** A laptop touchpad: the finger moves the cursor from where it is. */
    Pad,
    /** The picture itself is touched: a tap clicks right there. */
    Touch,
    /** Only looking (the picture above the touchpad): drag pans, double-tap zooms, a tap shows the controls. */
    View,
}

/** After a pad tap the button stays down this long: a second touch in that time drags with it, or double-clicks. */
internal const val TapHoldMs = 170L
/** Two taps on the picture this close reuse the first point, so the PC sees a double-click. */
private const val DoubleTapMs = 400L

private enum class Act { Pending, Move, Drag, Armed, Multi, Scroll, Transform, Pan, Done }

/** Touches on the picture or the pad, as mouse events and view moves. [onButton] = something was pressed on the PC. */
@Composable
internal fun Modifier.remoteTouch(role: TouchRole, view: PictureView, pointer: RemotePointer, enabled: Boolean,
    onButton: () -> Unit, onTap: () -> Unit = {}): Modifier {
    val button by rememberUpdatedState(onButton)
    val tapped by rememberUpdatedState(onTap)
    val scope = rememberCoroutineScope()
    val haptics = LocalHapticFeedback.current
    // Looking works without a connection: the last picture can still be zoomed while it reconnects.
    val active = enabled || role == TouchRole.View
    return pointerInput(role, view, pointer, active) {
        if (active) remoteGestures(role, view, pointer, scope, haptics, { button() }, { tapped() })
    }
}

private suspend fun PointerInputScope.remoteGestures(role: TouchRole, view: PictureView, pointer: RemotePointer,
    scope: CoroutineScope, haptics: HapticFeedback, onButton: () -> Unit, onTap: () -> Unit) {
    val notch = 20.dp.toPx()
    val slop = viewConfiguration.touchSlop
    val pad = role == TouchRole.Pad
    val touch = role == TouchRole.Touch
    fun at(position: Offset, clamp: Boolean = false): String? =
        toRemote(view.frame(), position.x, position.y, clamp)?.let { (x, y) -> InputEvent.abs(x, y) }
    fun click(button: MouseButton, point: String? = null) { pointer.sendButton(InputEvent.click(button), point); onButton() }

    // Pad: the left button, still down from the last tap, and the timer that lets it go.
    var held: Job? = null
    var viewJob: Job? = null
    var lastTapAt = Long.MIN_VALUE / 2
    var lastTapPosition = Offset.Zero
    var lastTapPoint: String? = null

    awaitEachGesture {
        val first = awaitFirstDown(requireUnconsumed = false)
        first.consume()
        pointer.stopFling()
        viewJob?.cancel()
        val sinceTap = first.uptimeMillis - lastTapAt
        val again = sinceTap <= DoubleTapMs && (first.position - lastTapPosition).getDistance() <= slop * 3
        // Pad: this touch came while the tap's button is still down; the button is ours to drag with or to let go.
        var owed = pad && held?.isActive == true
        val follow = owed
        if (owed) held?.cancel()
        fun release() {
            if (owed) pointer.endDrag()
            owed = false
        }
        var act = Act.Pending
        var fingers = 1
        var tap = true
        var motion = Offset.Zero
        var scale = 1f
        var lastTime = first.uptimeMillis
        var travelled = Offset.Zero
        val trackpad = TrackpadMotion()
        val velocity = VelocityTracker()
        val deadline = first.uptimeMillis + viewConfiguration.longPressTimeoutMillis
        try {
            while (true) {
                var event: PointerEvent
                if (act == Act.Pending && role != TouchRole.View) {
                    val left = deadline - currentEvent.changes.maxOf { it.uptimeMillis }
                    val next = if (left > 0) withTimeoutOrNull(left) { awaitPointerEvent() } else null
                    if (next == null) {
                        // The finger is resting.
                        tap = false
                        act = when {
                            follow -> { owed = false; Act.Drag }
                            // Touch: armed. Moving now drags, lifting opens the right-click menu.
                            touch -> if (at(first.position) != null) Act.Armed else Act.Done
                            // Pad: the menu opens at once and the same finger can walk onto it.
                            else -> { if (!view.buttonHeld) click(MouseButton.Right); trackpad.begin(0f); Act.Move }
                        }
                        if (act != Act.Done) haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                        motion = Offset.Zero
                        continue
                    }
                    event = next
                } else event = awaitPointerEvent()

                if (event.changes.any { it.isConsumed }) { tap = false; break }
                val now = event.changes.maxOf { it.uptimeMillis }
                val elapsed = now - lastTime
                lastTime = now
                val down = event.changes.count { it.pressed }
                if (down == 0) break
                fingers = maxOf(fingers, down)
                if (down >= 2) {
                    if (act == Act.Pending || act == Act.Move || act == Act.Drag || act == Act.Armed || act == Act.Pan) {
                        if (act == Act.Drag) pointer.endDrag()
                        release()
                        tap = act == Act.Pending
                        act = Act.Multi
                        motion = Offset.Zero
                    }
                    val pan = event.calculatePan()
                    val factor = event.calculateZoom()
                    scale *= factor
                    motion += pan
                    if (act == Act.Multi || act == Act.Scroll) {
                        val pinch = abs(scale - 1f) * event.calculateCentroidSize()
                        if (act == Act.Multi && maxOf(pinch, motion.getDistance()) >= slop) {
                            tap = false
                            act = if (role == TouchRole.View || pinch > motion.getDistance() || (down >= 3 && view.zoomed)) Act.Transform else Act.Scroll
                            // Touch: scroll what is under the fingers, not where the cursor was left.
                            if (act == Act.Scroll && touch) at(event.calculateCentroid(), clamp = true)?.let(pointer::moveTo)
                        } else if (act == Act.Scroll && abs(scale - 1f) > .2f) act = Act.Transform // a scroll that became a real pinch
                    }
                    if (act == Act.Transform) {
                        view.touching = true
                        view.transform(event.calculateCentroid(useCurrent = false), pan, factor)
                    } else if (act == Act.Scroll) {
                        // Natural scrolling: the page follows the fingers, in fine wheel units.
                        travelled += pan
                        velocity.addPosition(now, travelled)
                        pointer.scrollBy(wheelUnits(-pan.x, notch), wheelUnits(pan.y, notch))
                    }
                } else if (fingers == 1) {
                    val change = event.changes.first { it.pressed }
                    var delta = change.position - change.previousPosition
                    motion += delta
                    if (act == Act.Pending && motion.getDistance() >= slop) {
                        tap = false
                        // Start from the movement past the slop, so nothing jumps by the slop's width.
                        val (ex, ey) = beyondSlop(motion.x, motion.y, slop)
                        delta = Offset(ex, ey)
                        act = when {
                            pad -> {
                                val sinceDown = (now - first.uptimeMillis).toFloat()
                                trackpad.begin(if (sinceDown > 0f) motion.getDistance() / density / sinceDown else 0f)
                                if (follow) { owed = false; haptics.performHapticFeedback(HapticFeedbackType.GestureThresholdActivate); Act.Drag }
                                else Act.Move
                            }
                            view.zoomed -> { view.touching = true; Act.Pan }
                            touch -> at(first.position)?.let { pointer.moveTo(it); Act.Scroll } ?: Act.Done
                            else -> Act.Done
                        }
                    } else if (act == Act.Armed && motion.getDistance() >= slop / 2) {
                        act = if (pointer.beginDrag(at(first.position))) Act.Drag else Act.Done
                        onButton()
                    }
                    when (act) {
                        Act.Move, Act.Drag -> if (pad) {
                            val (dx, dy) = trackpad.step(delta.x, delta.y, elapsed.toFloat(), density,
                                trackpadScale(view.picture?.sourceWidth ?: 0, view.fittedWidth, view.zoom))
                            if (dx != 0 || dy != 0) pointer.moveBy(dx, dy)
                        } else at(change.position, clamp = true)?.let(pointer::moveTo)
                        Act.Pan -> { travelled += delta; velocity.addPosition(now, travelled); view.panBy(delta) }
                        Act.Scroll -> {
                            travelled += delta
                            velocity.addPosition(now, travelled)
                            pointer.scrollBy(wheelUnits(-delta.x, notch), wheelUnits(delta.y, notch))
                        }
                        else -> Unit
                    }
                } else if (tap && event.changes.any { it.pressed && (it.position - it.previousPosition).getDistance() > slop }) tap = false
                event.changes.forEach { it.consume() }
            }
            // Sample the lift too, so fingers that rested before lifting don't fling with stale speed.
            if (act == Act.Scroll || act == Act.Pan) velocity.addPosition(lastTime, travelled)
            when (act) {
                Act.Scroll -> velocity.calculateVelocity().let { pointer.fling(wheelUnits(-it.x, notch), wheelUnits(it.y, notch)) }
                Act.Pan -> velocity.calculateVelocity().let { v -> viewJob = scope.launch { view.glide(Offset(v.x, v.y)) } }
                Act.Armed -> click(MouseButton.Right, at(first.position))
                else -> Unit
            }
            if (tap && lastTime < deadline && !(pad && view.buttonHeld)) when {
                role == TouchRole.View -> {
                    if (fingers == 1 && again) viewJob = scope.launch { view.toggleZoom(first.position) }
                    else if (fingers == 1) onTap()
                    lastTapAt = if (again) Long.MIN_VALUE / 2 else lastTime
                    lastTapPosition = first.position
                }
                fingers >= 2 -> (if (touch) at(first.position) else null).let { point ->
                    if (pad || point != null) click(if (fingers == 2) MouseButton.Right else MouseButton.Middle, point)
                }
                touch -> {
                    val point = (if (again) lastTapPoint else null) ?: at(first.position)
                    if (point != null) {
                        click(MouseButton.Left, point)
                        lastTapPoint = point
                        lastTapPosition = first.position
                        lastTapAt = lastTime
                    }
                }
                else -> {
                    // Pressed at once, so a tap feels immediate; let go a moment later unless a drag takes it over.
                    release()
                    if (pointer.beginDrag(null)) held = scope.launch {
                        delay(TapHoldMs)
                        pointer.endDrag()
                    }
                    onButton()
                }
            }
        } finally {
            if (act == Act.Drag) pointer.endDrag()
            release()
            view.touching = false
        }
    }
}
