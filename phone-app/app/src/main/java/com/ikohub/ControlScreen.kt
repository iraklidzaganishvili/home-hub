package com.ikohub

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.os.SystemClock
import android.view.Surface
import android.view.WindowManager
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.dp
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.ikohub.control.PcMonitors
import com.ikohub.control.PcProblem
import com.ikohub.control.PcState
import com.ikohub.control.PictureView
import com.ikohub.control.PointMode
import com.ikohub.control.PowerAction
import com.ikohub.control.PowerSheet
import com.ikohub.control.RemoteActions
import com.ikohub.control.RemoteKeyboard
import com.ikohub.control.RemoteLayout
import com.ikohub.control.RemoteUi
import com.ikohub.control.StickyMods
import com.ikohub.control.WakeWindowMs
import com.ikohub.control.backoffMs
import com.ikohub.control.pcMonitors
import com.ikohub.control.pcState
import com.ikohub.control.power
import com.ikohub.control.powerActions
import com.ikohub.control.showMonitor
import com.ikohub.control.wakePc
import com.ikohub.ui.kit.HubGroup
import com.ikohub.ui.kit.HubRow
import com.ikohub.ui.kit.HubSegmented
import com.ikohub.ui.kit.HubSpace
import com.ikohub.ui.kit.HubType
import com.ikohub.ui.kit.LocalHubShell
import com.ikohub.ui.kit.RowPlace
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** What the user chose last time: how to point, the picture's quality, the keyboard's word suggestions. */
private class RemotePrefs(context: Context) {
    private val store = context.applicationContext.getSharedPreferences("remote", Context.MODE_PRIVATE)
    var mode: PointMode
        get() = PointMode.entries.firstOrNull { it.name == store.getString("mode", null) } ?: PointMode.Pad
        set(value) = store.edit().putString("mode", value.name).apply()
    var quality: StreamQuality
        get() = StreamQuality(store.getInt("height", 1080), store.getInt("mbps", 16), store.getBoolean("jpeg", false), store.getInt("fps", AutoFps.CHOICE))
        set(value) = store.edit().putInt("height", value.height).putInt("mbps", value.mbps).putBoolean("jpeg", value.jpeg).putInt("fps", value.fps).apply()
    var suggestions: Boolean
        get() = store.getBoolean("suggestions", false)
        set(value) = store.edit().putBoolean("suggestions", value).apply()
}

/** How the stream does over the last two seconds. */
private data class LinkSample(val fps: Int, val rttMs: Int?, val poor: Boolean)

private enum class RemoteSheet { Power, Options }

/** This many refusals in a row mean another device; the first ones can be our own old connection timing out on the PC. */
private const val BusyAfter = 4

/**
 * The phone as the PC's screen, mouse and keyboard, full screen from Machines. This part keeps the connections and the
 * state; `control/RemoteLayout.kt` draws it. [compact] is no longer needed: the layout follows the phone's orientation.
 */
@Composable
internal fun ControlScreen(config: HubConfig, foreground: Boolean, @Suppress("UNUSED_PARAMETER") compact: Boolean) {
    val shell = LocalHubShell.current
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val api = remember(config) { HubApi(config) }
    val connection = remember(api) { ControlConnection(api) }
    val prefs = remember { RemotePrefs(context) }
    val view = remember { PictureView() }
    val mods = remember { StickyMods() }
    val inputReady by connection.inputReady.collectAsState()
    val video by connection.videoState.collectAsState()
    val picture by connection.picture.collectAsState()
    val side by PcHost.side.collectAsState()
    val here = side?.takeIf { it.url == config.pc }
    val arch = here?.os == "Arch"
    val supported = here?.has("screen") != false
    val hasMonitors = here?.features?.contains("monitors") == true

    var surface by remember { mutableStateOf<Surface?>(null) }
    var online by remember(api) { mutableStateOf<Boolean?>(null) }
    var reconnect by remember(api) { mutableIntStateOf(0) }
    var inputError by remember(api) { mutableStateOf<Throwable?>(null) }
    var videoError by remember(api) { mutableStateOf<Throwable?>(null) }
    var busy by remember(api) { mutableIntStateOf(0) }
    var wakeSentAt by remember { mutableStateOf<Long?>(null) }
    var stateNote by remember { mutableStateOf<String?>(null) }
    var leaving by remember { mutableStateOf<PowerAction?>(null) }
    var notice by remember { mutableStateOf<String?>(null) }
    var monitors by remember(api) { mutableStateOf<PcMonitors?>(null) }
    var mode by remember { mutableStateOf(prefs.mode) }
    var quality by remember { mutableStateOf(prefs.quality) }
    var suggestions by remember { mutableStateOf(prefs.suggestions) }
    var auto by remember { mutableStateOf(AutoFps()) }
    var link by remember(api) { mutableStateOf<LinkSample?>(null) }
    var sheet by remember { mutableStateOf<RemoteSheet?>(null) }
    var typing by remember { mutableStateOf(false) }
    var shortcuts by remember { mutableStateOf(false) }
    // Bumped whenever the PC caret may move behind the keyboard's back (key rows, clicks): resets its buffer.
    var keyboardReset by remember { mutableIntStateOf(0) }
    // What actually streams: Auto resolved to its current step, so an Auto step reconnects at the new rate.
    val streamQuality = quality.copy(fps = streamFps(quality.fps, auto.fps))

    // Sockets live from ON_START to ON_STOP: leaving the app or turning the screen off stops the PC's stream, and
    // coming back reconnects on its own.
    val owner = LocalLifecycleOwner.current
    var started by remember(owner) { mutableStateOf(owner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) }
    DisposableEffect(owner) {
        val observer = LifecycleEventObserver { _, event -> started = streamWanted(event, started) }
        owner.lifecycle.addObserver(observer)
        onDispose { owner.lifecycle.removeObserver(observer) }
    }
    val streaming = started && supported

    LaunchedEffect(api, started) {
        if (!started) return@LaunchedEffect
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
            val since = SystemClock.elapsedRealtime()
            val error = attempt { connection.runInput() }.exceptionOrNull()
            inputError = error
            busy = if (error is PcBusy) busy + 1 else 0
            failures = if (SystemClock.elapsedRealtime() - since > 10_000) 0 else failures + 1
            delay(backoffMs(failures - 1, 500, 8_000))
        }
    }
    LaunchedEffect(connection, streaming, streamQuality, surface, reconnect) {
        val output = surface ?: return@LaunchedEffect
        if (!streaming) return@LaunchedEffect
        var failures = 0
        while (true) {
            val since = SystemClock.elapsedRealtime()
            videoError = attempt { connection.runVideo(streamQuality, output) }.exceptionOrNull()
            failures = if (SystemClock.elapsedRealtime() - since > 10_000) 0 else failures + 1
            delay(backoffMs(failures - 1))
        }
    }
    LaunchedEffect(video.showingFrame) { if (video.showingFrame) videoError = null }
    LaunchedEffect(inputReady) { if (inputReady) { inputError = null; busy = 0 } }
    LaunchedEffect(connection, streaming, streamQuality) {
        link = null
        if (!streaming) return@LaunchedEffect
        var drops = connection.droppedFrames()
        var received = connection.receivedFrames()
        var rendered = connection.shownFrames()
        var bad = 0
        while (true) {
            delay(AutoFps.SAMPLE_MS)
            val seconds = AutoFps.SAMPLE_MS / 1000f
            val fps = ((connection.shownFrames() - rendered) / seconds).toInt()
            val sent = ((connection.receivedFrames() - received) / seconds).toInt()
            val dropped = connection.droppedFrames() - drops
            drops += dropped; received = connection.receivedFrames(); rendered = connection.shownFrames()
            val state = connection.videoState.value
            val rtt = connection.inputRtt.value
            if (!state.showingFrame || state.status != null) { bad = 0; continue }
            val target = state.streamFps.takeIf { it > 0 } ?: streamQuality.fps
            val late = lateWindow(dropped, fps, expectedFps(target, sent, rtt))
            // Two samples in a row, so one hiccup says nothing.
            bad = if (late || (rtt ?: 0) >= SlowRttMs) bad + 1 else 0
            link = LinkSample(fps, rtt, bad >= 2)
            // Only a running H.264 picture is judged for Auto (not a lock screen, a reconnect or the JPEG fallback).
            if (quality.fps == AutoFps.CHOICE && !state.jpeg && !quality.jpeg) auto = auto.sample(SystemClock.elapsedRealtime(), late)
        }
    }
    LaunchedEffect(api, online, hasMonitors, reconnect) {
        if (online == true && hasMonitors) attempt { api.pcMonitors() }.onSuccess { monitors = it }
    }
    LaunchedEffect(online) { if (online == true) { wakeSentAt = null; stateNote = null } }
    LaunchedEffect(wakeSentAt) { if (wakeSentAt != null) { delay(WakeWindowMs); wakeSentAt = null } }
    LaunchedEffect(leaving) { if (leaving != null) { delay(if (leaving?.comesBack == true) 240_000 else 30_000); leaving = null } }
    LaunchedEffect(notice) { if (notice != null) { delay(3_500); notice = null } }

    val problem = when {
        !supported -> PcProblem.Unsupported
        inputError is AccessDenied || videoError is AccessDenied -> PcProblem.Denied
        busy >= BusyAfter -> PcProblem.Busy
        videoError is NoVideo -> PcProblem.NoPicture
        else -> null
    }
    val state = pcState(online, inputReady, video.statusCode, video.showingFrame, wakeSentAt?.let { SystemClock.elapsedRealtime() - it },
        problem, seen = picture != null, leaving = leaving)
    // The PC went away and came back: whatever was asked of it is done.
    var wasGone by remember { mutableStateOf(false) }
    LaunchedEffect(state, online) {
        if (leaving != null && online == false) wasGone = true
        if (state == PcState.Online && wasGone) { leaving = null; wasGone = false }
    }
    val enabled = foreground && inputReady && (online ?: true)

    val window = LocalView.current
    DisposableEffect(window, enabled) {
        val previous = window.keepScreenOn
        if (enabled) window.keepScreenOn = true
        onDispose { window.keepScreenOn = previous }
    }
    FullScreen(LocalConfiguration.current.let { it.screenWidthDp > it.screenHeightDp })

    // The keyboard: closed when the phone closes it, or when it never came up.
    val density = LocalDensity.current
    val ime = WindowInsets.ime
    val imeVisible by remember(density) { derivedStateOf { ime.getBottom(density) > 0 } }
    val imeShown by rememberUpdatedState(imeVisible)
    var imeOpened by remember { mutableStateOf(false) }
    LaunchedEffect(typing, imeVisible, enabled) {
        if (!typing) imeOpened = false
        else if (!enabled || (!imeVisible && imeOpened)) typing = false
        else if (imeVisible) imeOpened = true
    }
    LaunchedEffect(typing) { if (typing) { delay(2_500); if (!imeShown) typing = false } }
    BackHandler(shortcuts) { shortcuts = false }

    fun send(name: String, extra: Set<ModifierKey> = emptySet()) {
        connection.send(InputEvent.key(name, mods.held.keys + extra))
        mods.used()
        keyboardReset++
    }
    fun wake() {
        wakeSentAt = SystemClock.elapsedRealtime()
        stateNote = null
        scope.launch {
            wakePc(config, api).onFailure { stateNote = "The wake signal didn't go out. laptop has to be on for it."; wakeSentAt = null }
        }
    }
    val current by rememberUpdatedState(state)
    val actions = remember(connection, shell) {
        RemoteActions(
            back = shell.closeRemote,
            mode = { mode = it; prefs.mode = it },
            monitor = { chosen ->
                val before = monitors
                monitors = before?.copy(current = chosen.name)
                scope.launch {
                    attempt { api.showMonitor(chosen.name) }.onSuccess { monitors = it }
                        .onFailure { monitors = before; notice = "Couldn't switch to the ${chosen.label.lowercase()} screen" }
                }
            },
            keyboard = { typing = it; if (it) shortcuts = false },
            shortcuts = { shortcuts = it; if (it) typing = false },
            power = { sheet = RemoteSheet.Power },
            options = { sheet = RemoteSheet.Options },
            state = {
                when (current) {
                    PcState.Offline, PcState.Waking -> wake()
                    PcState.Denied -> shell.openSettings()
                    PcState.Unsupported -> scope.launch { attempt { PcHost.check(config, force = true) } }
                    else -> { busy = 0; reconnect++ }
                }
            },
            key = { send(it) },
            shortcut = { send(it.key, it.mods) },
            pressed = { keyboardReset++ },
            surface = { surface = it; if (it == null) connection.surfaceLost() },
        )
    }
    val poor = link?.takeIf { it.poor }?.let(::readout)
    RemoteLayout(RemoteUi(state, arch, mode, monitors, typing, shortcuts, enabled, poor, notice, stateNote, leaving),
        connection, connection, view, mods, actions) {
        if (typing && enabled) RemoteKeyboard(mods.held.keys, !suggestions, connection::send, keyboardReset) { mods.used() }
    }
    when (sheet) {
        RemoteSheet.Power -> PowerSheet(powerActions(config, side), { sheet = null }) { action ->
            sheet = null
            scope.launch {
                attempt { api.power(action) }.onFailure { notice = "${action.label} didn't work" }.onSuccess {
                    if (action != PowerAction.Lock && action != PowerAction.ScreenOff) { wasGone = false; leaving = action }
                }
            }
        }
        RemoteSheet.Options -> OptionsSheet(quality, link?.takeIf { video.showingFrame }?.let(::readout), suggestions, { sheet = null },
            { suggestions = it; prefs.suggestions = it }) {
            if (it.fps == AutoFps.CHOICE && quality.fps != AutoFps.CHOICE) auto = AutoFps()
            quality = it
            prefs.quality = it
        }
        null -> Unit
    }
}

private fun readout(link: LinkSample): String = "${link.fps} fps" + link.rttMs?.let { ", $it ms" }.orEmpty()

private tailrec fun Context.activity(): Activity? = when (this) { is Activity -> this; is ContextWrapper -> baseContext.activity(); else -> null }

/** Landscape hides the phone's bars (a swipe from the edge shows them for a moment) and uses the room beside the camera. */
@Composable
private fun FullScreen(on: Boolean) {
    val view = LocalView.current
    DisposableEffect(view, on) {
        val window = view.context.activity()?.window
        if (!on || window == null) return@DisposableEffect onDispose { }
        val bars = WindowCompat.getInsetsController(window, view)
        val behavior = bars.systemBarsBehavior
        val cutout = window.attributes.layoutInDisplayCutoutMode
        bars.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        bars.hide(WindowInsetsCompat.Type.systemBars())
        window.attributes = window.attributes.apply { layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS }
        onDispose {
            bars.show(WindowInsetsCompat.Type.systemBars())
            bars.systemBarsBehavior = behavior
            window.attributes = window.attributes.apply { layoutInDisplayCutoutMode = cutout }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun OptionsSheet(quality: StreamQuality, live: String?, suggestions: Boolean, onDismiss: () -> Unit, onSuggestions: (Boolean) -> Unit,
    onQuality: (StreamQuality) -> Unit) {
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = MaterialTheme.colorScheme.surface) { RemoteOptions(quality, live, suggestions, onSuggestions, onQuality) }
}

/** Picture and keyboard choices; each one applies as it is tapped. [live] = what the stream does right now. */
@Composable
internal fun RemoteOptions(quality: StreamQuality, live: String?, suggestions: Boolean, onSuggestions: (Boolean) -> Unit, onQuality: (StreamQuality) -> Unit) {
    Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).navigationBarsPadding()
        .padding(start = HubSpace.gutter, end = HubSpace.gutter, bottom = HubSpace.l), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Column(Modifier.padding(start = 4.dp, bottom = 4.dp)) {
            Text("Picture", style = MaterialTheme.typography.headlineSmall, color = MaterialTheme.colorScheme.onSurface)
            Text(if (live == null) "Not connected" else "Now $live", style = HubType.meta, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (!quality.jpeg) {
            Label("Sharpness")
            HubSegmented(listOf(720, 1080, 1440), quality.height, { "${it}p" }) { onQuality(quality.copy(height = it)) }
            Label("Frames per second")
            HubSegmented(listOf(AutoFps.CHOICE) + FpsChoices.reversed(), quality.fps, { if (it == AutoFps.CHOICE) "Auto" else "$it" }) { onQuality(quality.copy(fps = it)) }
            Label("Data")
            HubSegmented(DataSteps, DataSteps.minBy { kotlin.math.abs(it - quality.mbps) }, { "$it Mbit" }) { onQuality(quality.copy(mbps = it)) }
        }
        HubGroup(Modifier.padding(top = 10.dp)) {
            HubRow("Simple picture", subtitle = "Slower; only if the video doesn't show", place = RowPlace.First, onClick = { onQuality(quality.copy(jpeg = !quality.jpeg)) },
                trailing = { Switch(quality.jpeg, null) })
            HubRow("Word suggestions", subtitle = "Corrects while you type", place = RowPlace.Last, onClick = { onSuggestions(!suggestions) },
                trailing = { Switch(suggestions, null) })
        }
    }
}

private val DataSteps = listOf(6, 16, 24)

@Composable
private fun Label(text: String) = Text(text, Modifier.padding(start = 4.dp, top = 6.dp), style = MaterialTheme.typography.titleSmall,
    color = MaterialTheme.colorScheme.onSurfaceVariant)
