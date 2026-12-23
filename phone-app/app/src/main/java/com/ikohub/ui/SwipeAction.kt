package com.ikohub.ui

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.spring
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.DraggableState
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.hapticfeedback.HapticFeedback
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.ikohub.ui.kit.HubMotion
import com.ikohub.ui.kit.HubTextButton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** A released swipe past this share of the row's width acts; a shorter one springs back (a fling acts too). */
internal const val SWIPE_ACT_SHARE = 0.4f
private val FLING_PER_SECOND = 900.dp
/** A row still on screen this long after its action (the action didn't take) comes back into place. */
private const val STAYED_MS = 700L

internal const val UNDO_BAR = "undo-bar"

/** The undo bar's fill: lighter than every surface it floats over (rows #30241D, cards, the #151210 background). */
private val UNDO_BAR_FILL = Color(0xFF4A3A30)

/**
 * Where a swiped row is. Only the draw phase reads [dx] and [armed], so following the finger redraws the row and never
 * rebuilds it; composition sees [moved] alone, which changes once when a swipe starts and once when it ends.
 */
@Stable
private class Slide(private val scope: CoroutineScope, private val haptic: HapticFeedback) {
    var dx by mutableFloatStateOf(0f)
        private set
    /** 0 = let go and it springs back, 1 = let go and it acts. */
    val armed = Animatable(0f)
    val moved by derivedStateOf { dx < 0f }
    var width = 0
    private var job: Job? = null
    private var gone = false

    private fun past(x: Float) = width > 0 && -x >= width * SWIPE_ACT_SHARE

    val drag = DraggableState { delta ->
        if (gone) return@DraggableState
        val next = (dx + delta).coerceIn(-width.toFloat(), 0f)
        if (past(next) != past(dx)) {
            val on = past(next)
            haptic.performHapticFeedback(if (on) HapticFeedbackType.GestureThresholdActivate else HapticFeedbackType.SegmentFrequentTick)
            scope.launch { armed.animateTo(if (on) 1f else 0f, HubMotion.snap()) }
        }
        dx = next
    }

    /** The finger is back on a row that was springing home: it stops where it is. */
    fun hold() { if (!gone) job?.cancel() }

    fun release(velocity: Float, fling: Float, act: () -> Unit) {
        if (gone) return
        gone = dx < 0f && (past(dx) || velocity < -fling)
        val acts = gone
        job = scope.launch {
            if (!acts) { home(velocity); return@launch }
            launch { armed.animateTo(1f, HubMotion.snap()) }
            // The spring's last pixels take long and show nothing: past 98% of the width the row is out.
            animate(dx, -width.toFloat(), velocity, spring(dampingRatio = 1f, stiffness = 600f, visibilityThreshold = width * 0.02f + 1f)) { x, _ ->
                dx = x.coerceIn(-width.toFloat(), 0f)
            }
            act()
            delay(STAYED_MS)
            home(0f)
            gone = false
        }
    }

    private suspend fun home(velocity: Float) {
        scope.launch { armed.animateTo(0f, HubMotion.snap()) }
        animate(dx, 0f, velocity, HubMotion.move()) { x, _ -> dx = x.coerceAtMost(0f) }
    }
}

/**
 * A row that a right-to-left swipe acts on (the user 12-03: end a chat, mark an alert seen, in one gesture instead of three
 * taps). As the row slides, [label] and [icon] show behind it on [color]: faded until the swipe passes
 * [SWIPE_ACT_SHARE] of the width (a haptic tick there), full past it. Released past it, or flung, the row slides out
 * and [onAct] runs; a short swipe springs back. The list then closes the gap (its items need `hubItem()`). The row and
 * what shows behind it are clipped to [shape], so no square corner peeks out; [surface] is painted under the row so the
 * colour behind never shows through it. [enabled] false = the plain row. TalkBack offers the same action by [label].
 */
@Composable
internal fun SwipeAction(
    label: String,
    color: Color,
    onColor: Color,
    shape: Shape,
    surface: Color,
    enabled: Boolean,
    onAct: () -> Unit,
    modifier: Modifier = Modifier,
    icon: (@Composable () -> Unit)? = null,
    content: @Composable () -> Unit,
) {
    if (!enabled) {
        Box(modifier) { content() }
        return
    }
    val haptic = LocalHapticFeedback.current
    val scope = rememberCoroutineScope()
    val act by rememberUpdatedState(onAct)
    val slide = remember { Slide(scope, haptic) }
    val fling = with(LocalDensity.current) { FLING_PER_SECOND.toPx() }
    Box(modifier.clip(shape).onSizeChanged { slide.width = it.width }
        .semantics { customActions = listOf(CustomAccessibilityAction(label) { act(); true }) }) {
        if (slide.moved) Row(Modifier.matchParentSize().drawBehind { drawRect(lerp(color.copy(alpha = 0.45f), color, slide.armed.value.coerceIn(0f, 1f))) }
            .padding(end = 22.dp).graphicsLayer {
                // The word comes in with the finger, then gives a small nod when letting go would act.
                alpha = (-slide.dx / 56.dp.toPx()).coerceIn(0f, 1f)
                val s = 0.92f + 0.08f * slide.armed.value
                scaleX = s; scaleY = s
                transformOrigin = androidx.compose.ui.graphics.TransformOrigin(1f, 0.5f)
            }.clearAndSetSemantics {},
            horizontalArrangement = Arrangement.End, verticalAlignment = Alignment.CenterVertically) {
            icon?.let { it(); Spacer(Modifier.width(8.dp)) }
            Text(label, color = onColor, style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Bold)
        }
        Box(Modifier.graphicsLayer { translationX = slide.dx }.background(surface)
            .draggable(slide.drag, Orientation.Horizontal, onDragStarted = { slide.hold() },
                onDragStopped = { velocity -> slide.release(velocity, fling) { act() } })) {
            content()
        }
    }
}

/**
 * "Chat ended · Undo" while [queue] holds an action. It also keeps the queue's promise when the screen goes: leaving
 * the screen (this bar leaves composition) or the app ([foreground] false) runs the waiting action at once, so it is
 * never lost and (the queue settles each action once) never run twice.
 */
@Composable
internal fun UndoBar(
    queue: UndoQueue,
    foreground: Boolean,
    modifier: Modifier = Modifier,
) {
    DisposableEffect(queue) { onDispose { queue.flush() } }
    LaunchedEffect(foreground) { if (!foreground) queue.flush() }
    AnimatedContent(queue.pending, modifier, transitionSpec = {
        (slideInVertically(HubMotion.move()) { it / 2 } + fadeIn(HubMotion.fade()) togetherWith
            slideOutVertically(HubMotion.move()) { it / 2 } + fadeOut(HubMotion.fadeOut())) using SizeTransform(clip = false)
    }, contentAlignment = Alignment.BottomCenter, label = "undo") { p ->
        if (p != null) UndoRow(p.message) { if (queue.pending === p) queue.undo() } // a bar on its way out takes nothing back
    }
}

// 12-03: a clearly raised card on both tabs (the Claude tab's raisedHigh bar sank into the list's rows).
@Composable
private fun UndoRow(message: String, onUndo: () -> Unit) {
    val shape = RoundedCornerShape(18.dp)
    Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp).heightIn(min = 52.dp).shadow(10.dp, shape).background(UNDO_BAR_FILL, shape)
        .testTag(UNDO_BAR).padding(start = 18.dp, end = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(message, Modifier.weight(1f).padding(vertical = 8.dp).semantics { liveRegion = LiveRegionMode.Polite },
            color = MaterialTheme.colorScheme.onSurface, style = MaterialTheme.typography.bodyLarge)
        Box(Modifier.heightIn(min = 48.dp), Alignment.Center) { HubTextButton("Undo", onClick = onUndo) }
    }
}
