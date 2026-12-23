package com.ikohub.control

import android.graphics.Bitmap
import android.graphics.SurfaceTexture
import android.view.Surface
import android.view.TextureView
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.ikohub.InputEvent
import com.ikohub.MouseButton
import com.ikohub.ui.kit.HubMotion
import com.ikohub.ui.kit.HubShape
import kotlin.math.roundToInt
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest

/** What there is to see: the current picture's shape, its pixels when they come as JPEGs, and the PC's cursor. */
internal interface RemoteSource {
    val picture: StateFlow<PcPicture?>
    val frames: StateFlow<Bitmap?>
    val cursor: StateFlow<RemoteCursor?>
}

/**
 * The PC's screen. The video goes to a TextureView that a graphics layer moves and scales, JPEGs and the cursor are
 * drawn on a canvas above it: frames, the cursor, a pinch and the following view touch only draw and layer code.
 * [live] false keeps the last frame and dims it to [dim].
 */
@Composable
internal fun RemoteCanvas(source: RemoteSource, view: PictureView, role: TouchRole, pointer: RemotePointer, enabled: Boolean, live: Boolean,
    dim: Float, onSurface: (Surface?) -> Unit, onButton: () -> Unit, onTap: () -> Unit, modifier: Modifier = Modifier) {
    val picture by source.picture.collectAsState()
    if (view.picture != picture) androidx.compose.runtime.SideEffect { view.picture = picture }
    val frame = source.frames.collectAsState()
    val cursor = source.cursor.collectAsState()
    val shade = animateFloatAsState(if (live) 0f else dim, HubMotion.fade(), label = "dim")
    // The view goes where the cursor goes, except while fingers move it.
    LaunchedEffect(source, view, role == TouchRole.Touch) {
        if (role == TouchRole.Touch) return@LaunchedEffect
        snapshotFlow { cursor.value?.let { Triple(it.x, it.y, view.coveredBottom) } }.collectLatest {
            val at = cursor.value
            if (at != null && (view.zoomed || view.coveredBottom > 0f)) view.follow(at)
        }
    }
    Box(modifier.clipToBounds().onSizeChanged { view.viewport = it }) {
        // Never made transparent: a TextureView gets its surface by being drawn. The canvas covers it when it has nothing to say.
        VideoSurface(onSurface, Modifier.matchParentSize().graphicsLayer {
            val rect = view.frame()
            if (view.picture?.jpeg == false && !rect.isEmpty && size.width > 0f) {
                transformOrigin = TransformOrigin(0f, 0f)
                scaleX = rect.width / size.width
                scaleY = rect.height / size.height
                translationX = rect.left
                translationY = rect.top
            }
        })
        Canvas(Modifier.matchParentSize().semantics { contentDescription = "PC screen" }
            .remoteTouch(role, view, pointer, enabled, onButton, onTap)) {
            val rect = view.frame()
            val shown = view.picture
            if (rect.isEmpty || shown == null || shown.jpeg) drawRect(Color.Black)
            if (rect.isEmpty || shown == null) return@Canvas
            if (shown.jpeg) frame.value?.let {
                drawImage(it.asImageBitmap(), dstOffset = IntOffset(rect.left.roundToInt(), rect.top.roundToInt()),
                    dstSize = IntSize(rect.width.roundToInt().coerceAtLeast(1), rect.height.roundToInt().coerceAtLeast(1)),
                    filterQuality = FilterQuality.Medium)
            }
            if (shade.value > 0f) drawRect(Color.Black, alpha = shade.value)
            // The agent leaves the cursor out of the video and sends where it is; JPEGs already contain it.
            val at = cursor.value
            if (live && at != null) cursorAnchor(rect, at, shown.sourceWidth, shown.sourceHeight)?.let { (x, y) ->
                drawRemoteCursor(at, x, y, cursorScale(rect, shown.sourceWidth, at.size))
            }
        }
    }
}

/** Where the decoder draws. The surface lives as long as this view does, so the last frame outlives a lost connection. */
@Composable
private fun VideoSurface(onSurface: (Surface?) -> Unit, modifier: Modifier) {
    val callback by rememberUpdatedState(onSurface)
    AndroidView(factory = { context ->
        TextureView(context).apply {
            surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                private var output: Surface? = null
                override fun onSurfaceTextureAvailable(texture: SurfaceTexture, w: Int, h: Int) {
                    output = Surface(texture).also { callback(it) }
                }
                override fun onSurfaceTextureDestroyed(texture: SurfaceTexture): Boolean {
                    callback(null)
                    output?.release()
                    output = null
                    return true
                }
                override fun onSurfaceTextureSizeChanged(texture: SurfaceTexture, w: Int, h: Int) = Unit
                override fun onSurfaceTextureUpdated(texture: SurfaceTexture) = Unit
            }
        }
    }, modifier = modifier)
}

/** The touchpad under the picture: a plain surface like a laptop's, with its two buttons along the bottom edge. */
@Composable
internal fun Touchpad(view: PictureView, pointer: RemotePointer, enabled: Boolean, onButton: () -> Unit, modifier: Modifier = Modifier) {
    val c = MaterialTheme.colorScheme
    var used by remember { mutableStateOf(false) }
    val hint = animateFloatAsState(if (used) 0f else 1f, HubMotion.value(), label = "hint")
    val ready = animateFloatAsState(if (enabled) 1f else .45f, HubMotion.fade(), label = "ready")
    val rule = c.outlineVariant.copy(alpha = .55f)
    Column(modifier.graphicsLayer { alpha = ready.value }.clip(HubShape.card).background(c.surfaceContainer)) {
        Box(Modifier.fillMaxWidth().weight(1f).semantics { contentDescription = "Touchpad" }
            .remoteTouch(TouchRole.Pad, view, pointer, enabled, { used = true; onButton() })
            .pointerInput(Unit) { awaitEachGesture { awaitFirstDown(requireUnconsumed = false); used = true } }, contentAlignment = Alignment.Center) {
            Text("Tap to click, two fingers to scroll.\nTap, then hold and move to drag.", Modifier.padding(16.dp).graphicsLayer { alpha = hint.value },
                style = MaterialTheme.typography.bodyMedium, color = c.onSurfaceVariant.copy(alpha = .75f), textAlign = TextAlign.Center)
        }
        Box(Modifier.fillMaxWidth().height(1.dp).background(rule))
        Row(Modifier.fillMaxWidth().height(52.dp)) {
            PadButton("Left click", enabled, Modifier.weight(1f), {
                view.buttonHeld = true
                pointer.beginDrag(null)
                onButton()
            }) { view.buttonHeld = false; pointer.endDrag() }
            Box(Modifier.width(1.dp).fillMaxHeight().background(rule))
            PadButton("Right click", enabled, Modifier.weight(1f), {
                pointer.sendButton(InputEvent.down(MouseButton.Right))
                onButton()
            }) { pointer.sendButton(InputEvent.up(MouseButton.Right)) }
        }
    }
}

/** Down when the finger is down, up when it lifts: hold it and move on the pad with another finger to drag. */
@Composable
private fun PadButton(label: String, enabled: Boolean, modifier: Modifier, onDown: () -> Unit, onUp: () -> Unit) {
    val down by rememberUpdatedState(onDown)
    val up by rememberUpdatedState(onUp)
    val haptics = LocalHapticFeedback.current
    var pressed by remember { mutableStateOf(false) }
    val light = animateFloatAsState(if (pressed) 1f else 0f, HubMotion.fade(), label = "pad button")
    val fill = MaterialTheme.colorScheme.surfaceContainerHighest
    Box(modifier.fillMaxHeight().drawBehind { drawRect(fill, alpha = light.value) }.semantics {
        role = Role.Button
        contentDescription = label
        onClick { down(); up(); true }
    }.pointerInput(enabled) {
        if (!enabled) return@pointerInput
        awaitEachGesture {
            awaitFirstDown().consume()
            pressed = true
            haptics.performHapticFeedback(HapticFeedbackType.VirtualKey)
            down()
            try {
                while (true) {
                    val event = awaitPointerEvent()
                    event.changes.forEach { it.consume() }
                    if (event.changes.none { it.pressed }) break
                }
            } finally { pressed = false; up() }
        }
    }, contentAlignment = Alignment.Center) {
        Text(label, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}
