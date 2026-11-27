package com.ikohub

import android.graphics.Matrix
import android.graphics.SurfaceTexture
import android.os.SystemClock
import android.view.Surface
import android.view.TextureView
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.PointerEvent
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.findRootCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.ikohub.control.Frame
import com.ikohub.control.PcPower
import com.ikohub.control.PcState
import com.ikohub.control.PcStatusChip
import com.ikohub.control.PcStatusOverlay
import com.ikohub.control.RemoteKeyboard
import com.ikohub.control.TrackpadMotion
import com.ikohub.control.backoffMs
import com.ikohub.control.beyondSlop
import com.ikohub.control.cursorAnchor
import com.ikohub.control.cursorScale
import com.ikohub.control.drawRemoteCursor
import com.ikohub.control.fitFrame
import com.ikohub.control.pcState
import com.ikohub.control.toRemote
import com.ikohub.control.trackpadScale
import com.ikohub.control.wakePc
import com.ikohub.control.wheelUnits
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** A trackpad tap waits this long for a second touch (double-click, or tap-and-drag) before clicking. */
private const val TrackpadTapDelayMs = 200L
/** Two direct-touch taps this close in time (and space) reuse the first point so Windows sees a double-click. */
private const val DirectDoubleTapMs = 400L

@Composable
internal fun ControlScreen(config: HubConfig, foreground: Boolean, landscape: Boolean) {
    val api = remember(config) { HubApi(config) }
    val connection = remember(api) { ControlConnection(api) }
    val inputReady by connection.inputReady.collectAsState()
    val video by connection.videoState.collectAsState()
    val rtt by connection.inputRtt.collectAsState()
    var surface by remember { mutableStateOf<Surface?>(null) }
    var online by remember(api) { mutableStateOf<Boolean?>(null) }
    var reconnect by remember(api) { mutableIntStateOf(0) }
    var inputError by remember(api) { mutableStateOf<String?>(null) }
    var videoError by remember(api) { mutableStateOf<String?>(null) }
    var wakeSentAt by remember(api) { mutableStateOf<Long?>(null) }
    var wakeMessage by remember(api) { mutableStateOf<String?>(null) }
    var height by rememberSaveable { mutableIntStateOf(1080) }
    var mbps by rememberSaveable { mutableIntStateOf(16) }
    var jpeg by rememberSaveable { mutableStateOf(false) }
    var fps by rememberSaveable { mutableIntStateOf(AutoFps.CHOICE) }
    var auto by remember { mutableStateOf(AutoFps()) }
    var direct by rememberSaveable { mutableStateOf(false) }
    var plainKeys by rememberSaveable { mutableStateOf(true) }
    var qualitySettings by remember { mutableStateOf(false) }
    var powerSettings by remember { mutableStateOf(false) }
    var typing by remember { mutableStateOf(false) }
    var functionKeys by remember { mutableStateOf(false) }
    var mods by remember { mutableStateOf(emptySet<ModifierKey>()) }
    // Bumped whenever the PC caret may move behind the keyboard's back (key row, clicks): resets its buffer.
    var keyboardReset by remember { mutableIntStateOf(0) }
    val quality = StreamQuality(height, mbps, jpeg, fps)
    // What actually streams: Auto resolved to its current step, so an Auto step reconnects at the new rate.
    val streamQuality = quality.copy(fps = streamFps(fps, auto.fps))
    val scope = rememberCoroutineScope()
    // Sockets live from ON_START to ON_STOP: backgrounding, closing or screen-off stops the PC stream, and
    // coming back reconnects on its own with the same quality.
    val owner = LocalLifecycleOwner.current
    var streaming by remember(owner) {
        mutableStateOf(owner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED))
    }
    DisposableEffect(owner) {
        val observer = LifecycleEventObserver { _, event -> streaming = streamWanted(event, streaming) }
        owner.lifecycle.addObserver(observer)
        onDispose { owner.lifecycle.removeObserver(observer) }
    }

    LaunchedEffect(api, streaming) {
        if (!streaming) return@LaunchedEffect
        var failures = 0
        while (true) {
            val ok = withTimeoutOrNull(2_500) {
                attempt { api.execute(api.pc("health").build()) { true } }.getOrDefault(false)
            } ?: false
            failures = if (ok) 0 else failures + 1
            // One lost health check on a phone network is not "offline"; two in a row are.
            val next = if (ok) true else if (failures >= 2) false else online
            if (next == true && online == false) reconnect++
            online = next
            delay(if (ok) 3_000 else 2_000)
        }
    }
    LaunchedEffect(connection, streaming, reconnect) {
        if (!streaming) return@LaunchedEffect
        var failures = 0
        while (true) {
            val started = SystemClock.elapsedRealtime()
            val result = attempt { connection.runInput() }
            inputError = result.exceptionOrNull()?.message
            failures = if (SystemClock.elapsedRealtime() - started > 10_000) 0 else failures + 1
            delay(backoffMs(failures - 1, 500, 8_000))
        }
    }
    LaunchedEffect(connection, streaming, streamQuality, surface, reconnect) {
        val output = surface ?: return@LaunchedEffect
        if (!streaming) return@LaunchedEffect
        var failures = 0
        while (true) {
            videoError = null
            val started = SystemClock.elapsedRealtime()
            val result = attempt { connection.runVideo(streamQuality, output) }
            videoError = result.exceptionOrNull()?.message
            failures = if (SystemClock.elapsedRealtime() - started > 10_000) 0 else failures + 1
            delay(backoffMs(failures - 1))
        }
    }
    LaunchedEffect(connection, streaming, streamQuality, fps == AutoFps.CHOICE) {
        if (!streaming || fps != AutoFps.CHOICE || streamQuality.jpeg) return@LaunchedEffect
        var seen = connection.droppedFrames()
        while (true) {
            delay(AutoFps.SAMPLE_MS)
            val dropped = connection.droppedFrames()
            val state = connection.videoState.value
            // Only judge a running H.264 picture (not a lock screen, a reconnect or the JPEG fallback).
            if (state.showingFrame && state.status == null && !state.jpeg) {
                val target = state.streamFps.takeIf { it > 0 } ?: streamQuality.fps
                auto = auto.sample(SystemClock.elapsedRealtime(), lateWindow(dropped - seen, state.fps, target))
            }
            seen = dropped
        }
    }
    LaunchedEffect(online) {
        if (online == true) {
            wakeSentAt = null
            wakeMessage = null
        }
    }

    val reachable = online ?: inputReady
    val enabled = foreground && inputReady && reachable
    val state = pcState(online, inputReady, video.statusCode, video.showingFrame,
        wakeSentAt?.let { SystemClock.elapsedRealtime() - it })
    val view = LocalView.current
    DisposableEffect(view, enabled) {
        val previous = view.keepScreenOn
        if (enabled) view.keepScreenOn = true
        onDispose { view.keepScreenOn = previous }
    }
    val density = LocalDensity.current
    val imeBottom = WindowInsets.ime.getBottom(density)
    val imeVisible = imeBottom > 0
    var imeOpened by remember { mutableStateOf(false) }
    LaunchedEffect(typing, imeVisible, enabled) {
        if (!typing) imeOpened = false
        else if (!enabled || (!imeVisible && imeOpened)) typing = false
        else if (imeVisible) imeOpened = true
    }
    val imeShown by rememberUpdatedState(imeVisible)
    LaunchedEffect(typing) {
        // If the keyboard never appeared, untoggle the chip so the next tap retries cleanly.
        if (typing) {
            delay(2_500)
            if (!imeShown) typing = false
        }
    }
    // The Scaffold's bottom bar sits under the keyboard; only lift the controls by the part of the
    // keyboard that overlaps this screen, so the stream and the key row stay visible above it.
    var gapBelow by remember { mutableIntStateOf(0) }
    val imeLift = with(density) { (imeBottom - gapBelow).coerceAtLeast(0).toDp() }
    fun sendKey(name: String) {
        connection.send(InputEvent.key(name, mods))
        if (mods.isNotEmpty()) mods = emptySet()
        keyboardReset++
    }

    Column(Modifier.fillMaxSize()
        .onGloballyPositioned { coordinates ->
            val root = coordinates.findRootCoordinates()
            gapBelow = (root.size.height - coordinates.boundsInRoot().bottom).roundToInt().coerceAtLeast(0)
        }
        .padding(bottom = imeLift)
        .padding(horizontal = 12.dp, vertical = if (landscape) 2.dp else 8.dp),
        verticalArrangement = Arrangement.spacedBy(if (landscape) 2.dp else 8.dp)) {
        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(7.dp), verticalAlignment = Alignment.CenterVertically) {
            PcStatusChip(state) { powerSettings = true }
            AssistChip(onClick = { powerSettings = true }, label = { Text("Power") })
            FilterChip(selected = typing, onClick = { typing = !typing }, enabled = enabled,
                label = { Text("Keyboard") })
            FilterChip(selected = direct, onClick = { direct = !direct },
                label = { Text(if (direct) "Direct touch" else "Trackpad") })
            AssistChip(onClick = { qualitySettings = true }, label = {
                val rate = video.streamFps.takeIf { it > 0 && !video.jpeg } ?: streamQuality.fps
                val mode = if (video.jpeg || quality.jpeg) "JPEG" else "${quality.height}p$rate"
                val render = video.fps.takeIf { it > 0 }?.let { " · ${it} fps" }.orEmpty()
                val latency = rtt?.let { " · ${it} ms RTT" }.orEmpty()
                Text(mode + render + latency)
            })
        }

        Box(Modifier.fillMaxWidth().weight(1f).clip(RoundedCornerShape(14.dp)).background(Color(0xFF0E0C0B))) {
            RemoteCanvas(connection, video, direct, enabled, { surface = it }, { keyboardReset++ }, Modifier.fillMaxSize())
            val detail = video.status ?: if (!video.showingFrame) videoError ?: "Waiting for the PC screen"
                else if (!inputReady) inputError ?: "Connecting input…" else null
            PcStatusOverlay(state, detail, wakeMessage, onWake = {
                wakeSentAt = SystemClock.elapsedRealtime()
                wakeMessage = "Sending wake packet…"
                scope.launch {
                    wakeMessage = wakePc(config, api).exceptionOrNull()?.message ?: "Wake packet sent."
                }
            }, Modifier.align(Alignment.Center))
            if (typing && enabled) RemoteKeyboard(mods, plainKeys, connection::send, keyboardReset) { mods = emptySet() }
        }
        if (!landscape && !typing) Text(
            if (direct) "Tap to click · drag to drag · hold to right-click · two fingers to scroll or zoom"
            else "Swipe to move · tap to click · tap then drag to drag · hold or two-finger tap to right-click · two fingers to scroll · pinch to zoom",
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            ModifierKey.entries.forEach { key ->
                FilterChip(selected = key in mods, enabled = enabled,
                    onClick = { mods = if (key in mods) mods - key else mods + key },
                    label = { Text(key.label) })
            }
            FilterChip(selected = functionKeys, onClick = { functionKeys = !functionKeys }, enabled = enabled,
                label = { Text("Fn") })
            val keys = if (functionKeys) (1..12).map { "F$it" to "F$it" } else listOf("Esc" to "Esc", "Tab" to "Tab",
                "Enter" to "Enter", "←" to "Left", "↑" to "Up", "↓" to "Down", "→" to "Right", "⌫" to "Back",
                "Del" to "Del", "Home" to "Home", "End" to "End", "PgUp" to "PgUp", "PgDn" to "PgDn", "⊞" to "Win")
            keys.forEach { (label, key) ->
                AssistChip(onClick = { sendKey(key) }, enabled = enabled, label = { Text(label) })
            }
            if (typing) FilterChip(selected = !plainKeys, onClick = { plainKeys = !plainKeys },
                label = { Text("Predictive") })
        }
    }
    if (qualitySettings) QualitySheet(quality, { qualitySettings = false }) {
        height = it.height
        mbps = it.mbps
        jpeg = it.jpeg
        if (it.fps == AutoFps.CHOICE && fps != AutoFps.CHOICE) auto = AutoFps()
        fps = it.fps
        qualitySettings = false
    }
    if (powerSettings) PcPower(config, api, reachable) { powerSettings = false }
}

private enum class Gesture { Pending, Pointer, Drag, Multi, Scroll, Transform, Done }

@Composable
private fun RemoteCanvas(
    connection: ControlConnection,
    video: VideoState,
    direct: Boolean,
    enabled: Boolean,
    onSurface: (Surface?) -> Unit,
    onButton: () -> Unit,
    modifier: Modifier,
) {
    val buttonPressed by rememberUpdatedState(onButton)
    val current by connection.frames.collectAsState()
    // Read only while drawing, so the cursor's ~125 updates a second redraw this canvas without recomposing.
    val remoteCursor by connection.cursor.collectAsState()
    val image = remember(current) { current?.asImageBitmap() }
    val picture = if (video.jpeg) image?.let { IntSize(it.width, it.height) } else null
    val frame = picture ?: video.size?.let { IntSize(it.width, it.height) } ?: IntSize.Zero
    val frameState by rememberUpdatedState(frame)
    val sourceWidth by rememberUpdatedState(video.size?.sourceWidth ?: 0)
    var zoom by remember { mutableFloatStateOf(1f) }
    var shift by remember { mutableStateOf(Offset.Zero) }
    var viewport by remember { mutableStateOf(IntSize.Zero) }
    fun place(canvas: IntSize, z: Float = zoom, s: Offset = shift): Frame = fitFrame(
        canvas.width.toFloat(), canvas.height.toFloat(), frameState.width.toFloat(), frameState.height.toFloat(), z, s.x, s.y)
    val target = place(viewport)
    val surfaceCallback by rememberUpdatedState(onSurface)
    val haptics = LocalHapticFeedback.current

    Box(modifier.onSizeChanged { viewport = it }) {
        AndroidView(factory = { context ->
            TextureView(context).apply {
                isOpaque = false
                surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                    private var output: Surface? = null

                    override fun onSurfaceTextureAvailable(texture: SurfaceTexture, w: Int, h: Int) {
                        output = Surface(texture).also { surfaceCallback(it) }
                    }

                    override fun onSurfaceTextureDestroyed(texture: SurfaceTexture): Boolean {
                        surfaceCallback(null)
                        output?.release()
                        output = null
                        return true
                    }

                    override fun onSurfaceTextureSizeChanged(texture: SurfaceTexture, w: Int, h: Int) = Unit
                    override fun onSurfaceTextureUpdated(texture: SurfaceTexture) = Unit
                }
            }
        }, update = { view ->
            // Hidden until a new picture arrives, so a frame left over from before the app was backgrounded
            // never shows as if it were live.
            view.alpha = if (video.jpeg || !video.showingFrame) 0f else 1f
            if (!target.isEmpty) {
                view.setTransform(Matrix().apply {
                    setScale(target.width / viewport.width, target.height / viewport.height)
                    postTranslate(target.left, target.top)
                })
            } else view.setTransform(null)
        }, modifier = Modifier.matchParentSize())

        Canvas(Modifier.matchParentSize().semantics { contentDescription = "PC screen" }
            .pointerInput(connection, direct, enabled) {
                if (!enabled) return@pointerInput
                val notch = 20.dp.toPx()
                val slop = viewConfiguration.touchSlop
                fun absolute(position: Offset, clamp: Boolean = false): String? =
                    toRemote(place(size), position.x, position.y, clamp)?.let { (x, y) -> InputEvent.abs(x, y) }
                val right = InputEvent.click(MouseButton.Right)
                val left = InputEvent.click(MouseButton.Left)
                // Every click/drag may move the PC caret, so the keyboard's mirror buffer starts over.
                fun button(event: String, point: String? = null) = connection.sendButton(event, point).also { buttonPressed() }
                fun drag(point: String?) = connection.beginDrag(point).also { buttonPressed() }

                coroutineScope {
                    var pendingClick: Job? = null
                    var lastTapUp = Long.MIN_VALUE / 2
                    var lastTapPosition = Offset.Zero
                    var lastTapPoint: String? = null

                    awaitEachGesture {
                        val first = awaitFirstDown(requireUnconsumed = false)
                        first.consume()
                        connection.stopFling()
                        val sinceTap = first.uptimeMillis - lastTapUp
                        // Trackpad: a touch shortly after a tap turns the tap into a double-click or a drag.
                        val tapFollow = !direct && pendingClick?.isActive == true && sinceTap <= TrackpadTapDelayMs
                        if (tapFollow) pendingClick?.cancel()
                        // The cancelled tap's click is still owed unless this touch becomes a double-click or a drag.
                        var owedClick = tapFollow
                        fun flushClick() {
                            if (owedClick) button(left)
                            owedClick = false
                        }
                        val directRepeat = direct && sinceTap <= DirectDoubleTapMs &&
                            (first.position - lastTapPosition).getDistance() <= slop * 2
                        var state = Gesture.Pending
                        var multiple = false
                        var tap = true
                        var motion = Offset.Zero
                        val trackpad = TrackpadMotion()
                        var scrolled = Offset.Zero
                        var scale = 1f
                        var lastTime = first.uptimeMillis
                        val velocity = VelocityTracker()
                        val deadline = first.uptimeMillis + viewConfiguration.longPressTimeoutMillis
                        var event: PointerEvent
                        try {
                            while (true) {
                                if (state == Gesture.Pending) {
                                    val timeLeft = deadline - currentEvent.changes.maxOf { it.uptimeMillis }
                                    val next = if (timeLeft > 0) this.withTimeoutOrNull(timeLeft) { awaitPointerEvent() } else null
                                    if (next == null) {
                                        // Finger held still: tap-and-hold drags, otherwise right-click.
                                        tap = false
                                        state = if (tapFollow) {
                                            owedClick = false
                                            if (drag(null)) Gesture.Drag else Gesture.Pointer
                                        } else {
                                            val point = if (direct) absolute(first.position) else null
                                            if (!direct || point != null) {
                                                button(right, point)
                                                haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                                            }
                                            // Trackpad: a finger that rested a moment still moves the cursor
                                            // afterwards (e.g. onto the menu it opened) instead of going dead.
                                            if (direct) Gesture.Done else Gesture.Pointer.also { trackpad.begin(0f) }
                                        }
                                        continue
                                    }
                                    event = next
                                } else event = awaitPointerEvent()

                                if (event.changes.any { it.isConsumed }) {
                                    tap = false
                                    break
                                }
                                val now = event.changes.maxOf { it.uptimeMillis }
                                val elapsed = now - lastTime
                                lastTime = now
                                val fingers = event.changes.count { it.pressed }
                                if (fingers == 0) break
                                if (fingers >= 2) {
                                    if (!multiple) {
                                        if (state == Gesture.Drag) connection.endDrag()
                                        flushClick()
                                        tap = state == Gesture.Pending
                                        multiple = true
                                        state = Gesture.Multi
                                        motion = Offset.Zero
                                    }
                                    if (fingers > 2) tap = false
                                    val pan = event.calculatePan()
                                    val factor = event.calculateZoom()
                                    scale *= factor
                                    motion += pan
                                    val pinch = abs(scale - 1f) > .06f
                                    if (state == Gesture.Multi && (pinch || motion.getDistance() >= slop)) {
                                        state = if (pinch || (zoom > 1f && (direct || fingers >= 3)))
                                            Gesture.Transform else Gesture.Scroll
                                        tap = false
                                    }
                                    if (state == Gesture.Scroll && pinch) state = Gesture.Transform
                                    if (state == Gesture.Transform) {
                                        val oldZoom = zoom
                                        val nextZoom = (oldZoom * factor).coerceIn(1f, 4f)
                                        val center = Offset(size.width / 2f, size.height / 2f)
                                        val centroid = event.calculateCentroid(useCurrent = false)
                                        if (centroid.x.isFinite() && centroid.y.isFinite()) {
                                            val focus = centroid - center
                                            val desired = focus - (focus - shift) * (nextZoom / oldZoom) + pan
                                            val rect = place(size, nextZoom, desired)
                                            shift = if (rect.isEmpty) Offset.Zero
                                                else Offset(rect.centerX - center.x, rect.centerY - center.y)
                                            zoom = nextZoom
                                        }
                                    } else if (state == Gesture.Scroll) {
                                        // Natural scrolling: the page follows the fingers, in fine wheel units.
                                        scrolled += pan
                                        velocity.addPosition(now, scrolled)
                                        connection.scrollBy(wheelUnits(-pan.x, notch), wheelUnits(pan.y, notch))
                                    }
                                } else if (!multiple) {
                                    val pointer = event.changes.first { it.pressed }
                                    var delta = pointer.position - pointer.previousPosition
                                    motion += delta
                                    if (state == Gesture.Pending && motion.getDistance() >= slop) {
                                        tap = false
                                        if (!direct) {
                                            // Start from the movement past the slop, at the speed it took to get there.
                                            val (ex, ey) = beyondSlop(motion.x, motion.y, slop)
                                            delta = Offset(ex, ey)
                                            val sinceDown = (now - first.uptimeMillis).toFloat()
                                            trackpad.begin(if (sinceDown > 0f) motion.getDistance() / density / sinceDown else 0f)
                                        }
                                        state = when {
                                            direct -> {
                                                val point = absolute(first.position)
                                                if (point != null && drag(point)) Gesture.Drag else Gesture.Done
                                            }
                                            tapFollow -> {
                                                owedClick = false
                                                if (drag(null)) Gesture.Drag else Gesture.Pointer
                                            }
                                            else -> Gesture.Pointer
                                        }
                                    }
                                    if (state == Gesture.Pointer || state == Gesture.Drag) {
                                        if (direct) absolute(pointer.position, clamp = true)?.let(connection::moveTo)
                                        else {
                                            val fitted = place(size, 1f, Offset.Zero)
                                            val (dx, dy) = trackpad.step(delta.x, delta.y, elapsed.toFloat(), density,
                                                trackpadScale(sourceWidth, fitted.width, zoom))
                                            if (dx != 0 || dy != 0) connection.moveBy(dx, dy)
                                        }
                                    }
                                } else if (tap && event.changes.any {
                                    it.pressed && (it.position - it.previousPosition).getDistance() > slop
                                }) tap = false
                                event.changes.forEach { it.consume() }
                            }
                            if (state == Gesture.Scroll) {
                                // Sample the lift too, so fingers that rested before lifting don't fling stale speed.
                                velocity.addPosition(lastTime, scrolled)
                                val fling = velocity.calculateVelocity()
                                connection.fling(wheelUnits(-fling.x, notch), wheelUnits(fling.y, notch))
                            }
                            if (tap && lastTime < deadline) {
                                when {
                                    multiple -> {
                                        val point = if (direct) absolute(first.position) else null
                                        if (!direct || point != null) button(right, point)
                                    }
                                    direct -> {
                                        val point = (if (directRepeat) lastTapPoint else null) ?: absolute(first.position)
                                        if (point != null) {
                                            button(left, point)
                                            lastTapPoint = point
                                            lastTapPosition = first.position
                                            lastTapUp = if (directRepeat) Long.MIN_VALUE / 2 else lastTime
                                        }
                                    }
                                    tapFollow -> {
                                        owedClick = false
                                        connection.doubleClick()
                                        buttonPressed()
                                        lastTapUp = Long.MIN_VALUE / 2
                                    }
                                    else -> {
                                        lastTapUp = lastTime
                                        pendingClick = launch {
                                            delay(TrackpadTapDelayMs)
                                            button(left)
                                        }
                                    }
                                }
                            }
                        } finally {
                            if (state == Gesture.Drag) connection.endDrag()
                            flushClick()
                        }
                    }
                }
            }) {
            val bitmap = image
            if (video.jpeg && bitmap != null && !target.isEmpty) {
                drawImage(bitmap, dstOffset = IntOffset(target.left.roundToInt(), target.top.roundToInt()),
                    dstSize = IntSize(target.width.roundToInt().coerceAtLeast(1), target.height.roundToInt().coerceAtLeast(1)))
            }
            // The agent leaves the cursor out of the H.264 frames when it sends cursor messages; draw it here.
            val pointer = remoteCursor
            val source = video.size
            if (!video.jpeg && video.showingFrame && video.status == null && pointer != null && source != null) {
                cursorAnchor(target, pointer, source.sourceWidth, source.sourceHeight)?.let { (x, y) ->
                    drawRemoteCursor(pointer, x, y, cursorScale(target, source.sourceWidth, pointer.size))
                }
            }
        }
    }
}


@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun QualitySheet(quality: StreamQuality, onDismiss: () -> Unit, onApply: (StreamQuality) -> Unit) {
    var height by remember { mutableIntStateOf(quality.height) }
    var mbps by remember { mutableIntStateOf(quality.mbps) }
    var jpeg by remember { mutableStateOf(quality.jpeg) }
    var fps by remember { mutableIntStateOf(quality.fps) }
    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(24.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Stream quality", style = MaterialTheme.typography.headlineSmall)
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                listOf(720, 1080, 1440).forEach { choice ->
                    FilterChip(selected = height == choice, onClick = { height = choice },
                        label = { Text("${choice}p") }, enabled = !jpeg)
                }
            }
            Text("Frame rate")
            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                (FpsChoices + AutoFps.CHOICE).forEach { choice ->
                    FilterChip(selected = fps == choice, onClick = { fps = choice },
                        label = { Text(if (choice == AutoFps.CHOICE) "Auto" else "$choice") }, enabled = !jpeg)
                }
            }
            Text("$mbps Mbit/s")
            Slider(mbps.toFloat(), { mbps = it.roundToInt() }, valueRange = 4f..24f, steps = 19,
                enabled = !jpeg)
            FilterChip(selected = jpeg, onClick = { jpeg = !jpeg }, label = { Text("JPEG fallback") })
            Button(onClick = { onApply(StreamQuality(height, mbps, jpeg, fps)) }) { Text("Apply") }
        }
    }
}
