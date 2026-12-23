package com.ikohub.control

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import com.ikohub.ui.kit.Glyph
import com.ikohub.ui.kit.Glyphs
import com.ikohub.ui.kit.HubDot
import com.ikohub.ui.kit.HubIconButton
import com.ikohub.ui.kit.HubMotion
import com.ikohub.ui.kit.HubSegmented
import com.ikohub.ui.kit.HubShape
import com.ikohub.ui.kit.HubTone
import com.ikohub.ui.kit.hubPress
import kotlin.math.roundToInt
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** How the phone points at the PC. */
internal enum class PointMode(val label: String, val icon: Glyphs) { Pad("Touchpad", Glyphs.Touchpad), Touch("Touch", Glyphs.Hand) }

/** Everything the remote's layout shows; changes only when something is said differently, never per frame. */
@Immutable
internal data class RemoteUi(
    val state: PcState = PcState.Online,
    val arch: Boolean = true,
    val mode: PointMode = PointMode.Pad,
    val monitors: PcMonitors? = null,
    val typing: Boolean = false,
    val shortcuts: Boolean = false,
    /** The connection answers and takes input. */
    val enabled: Boolean = true,
    /** "22 fps, 180 ms": only while the stream is poor. */
    val poor: String? = null,
    /** Something just failed or was done, in a few words; goes away by itself. */
    val notice: String? = null,
    val stateNote: String? = null,
    val leaving: PowerAction? = null,
) {
    val superName: String get() = if (arch) "Super" else "Win"
}

/** What the layout asks for. */
internal class RemoteActions(
    val back: () -> Unit = {}, val mode: (PointMode) -> Unit = {}, val monitor: (PcMonitor) -> Unit = {}, val keyboard: (Boolean) -> Unit = {},
    val shortcuts: (Boolean) -> Unit = {}, val power: () -> Unit = {}, val options: () -> Unit = {}, val state: () -> Unit = {},
    val key: (String) -> Unit = {}, val shortcut: (Shortcut) -> Unit = {}, val pressed: () -> Unit = {},
    val surface: (android.view.Surface?) -> Unit = {},
)

/** The controls leave the picture alone after this long. */
private const val HideAfterMs = 4_000L

@Composable
internal fun RemoteLayout(ui: RemoteUi, source: RemoteSource, pointer: RemotePointer, view: PictureView, mods: StickyMods, actions: RemoteActions,
    modifier: Modifier = Modifier, startShown: Boolean = true, keyboard: @Composable () -> Unit = {}) {
    BoxWithConstraints(modifier.fillMaxSize().background(Color.Black)) {
        val wide = LocalConfiguration.current.let { it.screenWidthDp > it.screenHeightDp }
        var shown by remember { mutableStateOf(startShown) }
        var used by remember { mutableIntStateOf(0) }
        // Portrait at fit has room around the picture, so nothing needs to leave; TalkBack needs what it can't see coming.
        val touchHelp = (LocalContext.current.getSystemService(android.content.Context.ACCESSIBILITY_SERVICE)
            as? android.view.accessibility.AccessibilityManager)?.isTouchExplorationEnabled == true
        val hides = ui.state == PcState.Online && (wide || view.zoomed) && !touchHelp
        LaunchedEffect(hides, shown, used) { if (hides && shown) { delay(HideAfterMs); shown = false } }
        val controls = !hides || shown
        val hold = { used++; Unit }
        if (wide) Wide(ui, source, pointer, view, mods, actions, controls, hold, { shown = it }, keyboard)
        else Tall(ui, source, pointer, view, mods, actions, controls, hold, { shown = it }, keyboard)
    }
}

/** Portrait: the picture on top, the touchpad (or the shortcuts) under it, the keys at the thumb. */
@Composable
private fun Tall(ui: RemoteUi, source: RemoteSource, pointer: RemotePointer, view: PictureView, mods: StickyMods, actions: RemoteActions,
    controls: Boolean, hold: () -> Unit, show: (Boolean) -> Unit, keyboard: @Composable () -> Unit) {
    val live = ui.state.live
    val lower = live && (ui.shortcuts || (ui.mode == PointMode.Pad && !ui.typing))
    val open = animateFloatAsState(if (lower) 0f else 1f, HubMotion.move(), label = "pane")
    val role = when { ui.mode == PointMode.Touch -> TouchRole.Touch; ui.typing -> TouchRole.Pad; else -> TouchRole.View }
    Stack({ open.value }, view.picture?.let { it.width.toFloat() / it.height } ?: (16f / 9f), Modifier.windowInsetsPadding(WindowInsets.safeDrawing), {
        RemoteCanvas(source, view, role, pointer, ui.enabled, ui.state == PcState.Online, dimOf(ui.state), actions.surface, actions.pressed,
            { show(!controls) }, Modifier.fillMaxSize())
        keyboard()
        StateMessage(ui, actions)
        Shown(controls, Modifier.align(Alignment.TopCenter)) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 6.dp, vertical = 2.dp), verticalAlignment = Alignment.CenterVertically) {
                Round(Glyphs.ChevronLeft, "Close the remote", onClick = actions.back)
                if (ui.monitors?.next == null) Text(if (ui.arch) "pc" else "pc, Windows", Modifier.padding(start = 6.dp), style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurface)
                Spacer(Modifier.weight(1f))
                MonitorSwitch(ui.monitors) { hold(); actions.monitor(it) }
                Spacer(Modifier.weight(1f))
                // Nothing to turn off or adjust while no PC answers.
                if (live) {
                    Round(Glyphs.Power, "Power", onClick = actions.power)
                    Round(Glyphs.Settings, "Picture and keyboard", onClick = actions.options)
                }
            }
        }
        if (live) {
            Shown(controls && view.picture != null, Modifier.align(Alignment.BottomEnd)) { ZoomButton(view, Modifier.padding(end = 6.dp, bottom = 2.dp), hold) }
            Notice(ui, Modifier.align(Alignment.BottomStart).padding(start = 12.dp, bottom = 10.dp))
            if (!controls) Handle(Modifier.align(Alignment.TopCenter), upright = false) { show(true) }
        }
    }, {
        AnimatedContent(ui.shortcuts, transitionSpec = { fadeIn(HubMotion.fade()) togetherWith fadeOut(HubMotion.fadeOut()) }, label = "lower",
            modifier = Modifier.fillMaxSize().padding(horizontal = 12.dp)) { keys ->
            if (keys) ShortcutPanel(ui, actions, Modifier.fillMaxSize())
            else Touchpad(view, pointer, ui.enabled, actions.pressed, Modifier.fillMaxSize())
        }
    }) {
        if (live) Column(Modifier.fillMaxWidth().background(Color.Black).padding(horizontal = 12.dp).padding(top = 10.dp, bottom = 8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)) {
            KeyRows(mods, ui.superName, ui.enabled, wide = false, actions.key)
            if (!ui.typing) Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                // Large text needs the icons' room.
                val icons: ((PointMode) -> Glyphs)? = if (LocalDensity.current.fontScale > 1.15f) null else { it -> it.icon }
                HubSegmented(PointMode.entries, ui.mode, { it.label }, Modifier.weight(1f), icons, actions.mode)
                Tool(Glyphs.Keyboard, "Keyboard", ui.typing, ui.enabled) { actions.keyboard(!ui.typing) }
                Tool(Glyphs.Grid, "Shortcuts", ui.shortcuts, ui.enabled) { actions.shortcuts(!ui.shortcuts) }
            }
        }
    }
}

/** Landscape: the picture fills the phone; two rails stand in the black beside it and leave when not needed. */
@Composable
private fun Wide(ui: RemoteUi, source: RemoteSource, pointer: RemotePointer, view: PictureView, mods: StickyMods, actions: RemoteActions,
    controls: Boolean, hold: () -> Unit, show: (Boolean) -> Unit, keyboard: @Composable () -> Unit) {
    val live = ui.state.live
    Box(Modifier.fillMaxSize()) {
        RemoteCanvas(source, view, if (ui.mode == PointMode.Touch) TouchRole.Touch else TouchRole.Pad, pointer, ui.enabled, ui.state == PcState.Online,
            dimOf(ui.state), actions.surface, actions.pressed, {}, Modifier.fillMaxSize())
        keyboard()
        StateMessage(ui, actions)
        val rails = controls && !ui.typing
        Shown(rails, Modifier.align(Alignment.CenterStart)) {
            Column(Modifier.fillMaxHeight().windowInsetsPadding(WindowInsets.safeDrawing).padding(6.dp)) {
                Round(Glyphs.ChevronLeft, "Close the remote", onClick = actions.back)
                Spacer(Modifier.weight(1f))
                // Nothing to turn off or adjust while no PC answers.
                if (live) {
                    Round(Glyphs.Power, "Power", onClick = actions.power)
                    Round(Glyphs.Settings, "Picture and keyboard", onClick = actions.options)
                }
            }
        }
        if (live && !ui.shortcuts) Shown(rails, Modifier.align(Alignment.CenterEnd)) {
            Column(Modifier.fillMaxHeight().windowInsetsPadding(WindowInsets.safeDrawing).padding(6.dp), Arrangement.Center) {
                ui.monitors?.next?.let { next -> Round(Glyphs.Swap, "Show the ${next.label.lowercase()} screen") { hold(); actions.monitor(next) } }
                ZoomButton(view, onUse = hold)
                Round(ui.mode.icon, if (ui.mode == PointMode.Pad) "Touchpad, tap for touch" else "Touch, tap for touchpad") {
                    hold(); actions.mode(if (ui.mode == PointMode.Pad) PointMode.Touch else PointMode.Pad)
                }
                Round(Glyphs.Keyboard, "Keyboard", enabled = ui.enabled) { actions.keyboard(true) }
                Round(Glyphs.Grid, "Shortcuts", enabled = ui.enabled) { actions.shortcuts(true) }
            }
        }
        if (live && !controls && !ui.typing && !ui.shortcuts) Handle(Modifier.align(Alignment.CenterEnd)
            .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.End)), upright = true) { show(true) }
        if (live) Notice(ui, Modifier.align(Alignment.TopCenter).windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top)).padding(top = 10.dp))
        AnimatedVisibility(live && ui.shortcuts, Modifier.align(Alignment.CenterEnd), fadeIn(HubMotion.fade()), fadeOut(HubMotion.fadeOut())) {
            ShortcutPanel(ui, actions, Modifier.windowInsetsPadding(WindowInsets.safeDrawing).padding(10.dp).width(316.dp).fillMaxHeight())
        }
        if (live && ui.typing) {
            DisposableEffect(view) { onDispose { view.coveredBottom = 0f } }
            Box(Modifier.align(Alignment.BottomCenter).fillMaxWidth().onSizeChanged { view.coveredBottom = it.height.toFloat() }
                .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Bottom + WindowInsetsSides.Horizontal))
                .background(Color.Black.copy(alpha = .82f)).padding(horizontal = 10.dp, vertical = 6.dp)) {
                KeyRows(mods, ui.superName, ui.enabled, wide = true, actions.key)
            }
        }
    }
}

/** A lost picture is dimmed enough to read over; one that says nothing about now (asleep, locked) nearly disappears. */
private fun dimOf(state: PcState): Float = if (state == PcState.Reconnecting || state == PcState.Checking) .74f else .88f

/**
 * [pane] above [lower] above [dock]. [open] 0 = the pane is as tall as the picture with room for the controls above and
 * below it; 1 = it takes the lower part's place too, which slides out under the dock. Read while measuring only.
 */
@Composable
private fun Stack(open: () -> Float, ratio: Float, modifier: Modifier, pane: @Composable BoxScope.() -> Unit, lower: @Composable () -> Unit,
    dock: @Composable () -> Unit) {
    Layout({ Box(Modifier.clipToBounds(), content = pane); Box { lower() }; Box { dock() } }, modifier.fillMaxSize().clipToBounds()) { parts, limits ->
        val w = limits.maxWidth
        val bottom = parts[2].measure(Constraints(maxWidth = w, maxHeight = limits.maxHeight))
        val room = (limits.maxHeight - bottom.height).coerceAtLeast(0)
        val split = (w / ratio + 104.dp.toPx()).roundToInt().coerceAtMost((room * .62f).roundToInt())
        val paneHeight = (split + (room - split) * open()).roundToInt().coerceIn(0, room)
        val top = parts[0].measure(Constraints.fixed(w, paneHeight))
        // Not placed when it is fully out, so nothing under the dock can be touched or read aloud.
        val under = if (paneHeight < room) parts[1].measure(Constraints.fixed(w, room - split)) else null
        layout(w, limits.maxHeight) {
            top.place(0, 0)
            under?.place(0, paneHeight)
            bottom.place(0, room)
        }
    }
}

@Composable
private fun BoxScope.StateMessage(ui: RemoteUi, actions: RemoteActions) {
    val message = remember(ui.state, ui.arch, ui.leaving) { pcMessage(ui.state, ui.arch, ui.leaving) } ?: return
    PcStateMessage(message, Modifier.align(Alignment.Center), ui.stateNote, actions.state)
}

@Composable
private fun Shown(visible: Boolean, modifier: Modifier, content: @Composable () -> Unit) =
    AnimatedVisibility(visible, modifier, fadeIn(HubMotion.fade()), fadeOut(HubMotion.fadeOut())) { content() }

/** A control over the picture: always on its own dark disc, readable on any wallpaper. */
@Composable
private fun Round(icon: Glyphs, description: String, modifier: Modifier = Modifier, enabled: Boolean = true, onClick: () -> Unit) {
    val c = MaterialTheme.colorScheme
    Box(modifier.size(48.dp), contentAlignment = Alignment.Center) {
        Box(Modifier.size(42.dp).hubPress(CircleShape, enabled, label = description, onClick = onClick).background(c.surfaceContainer.copy(alpha = .92f)),
            contentAlignment = Alignment.Center) { Glyph(icon, if (enabled) c.onSurface else c.onSurface.copy(alpha = .38f), 20.dp, description = description) }
    }
}

@Composable
private fun ZoomButton(view: PictureView, modifier: Modifier = Modifier, onUse: () -> Unit) {
    val scope = rememberCoroutineScope()
    Round(if (view.zoomed) Glyphs.Minimize else Glyphs.ZoomIn, if (view.zoomed) "Show the whole screen" else "Zoom in", modifier) {
        onUse()
        scope.launch { view.toggleZoom() }
    }
}

/** A tool beside the pointing switch, filled while it is on. */
@Composable
private fun Tool(icon: Glyphs, description: String, on: Boolean, enabled: Boolean, onClick: () -> Unit) {
    val c = MaterialTheme.colorScheme
    Box(Modifier.width(54.dp).height(44.dp).hubPress(HubShape.pill, enabled, label = description, onClick = onClick)
        .background(if (on) c.primaryContainer else c.surfaceContainer), contentAlignment = Alignment.Center) {
        Glyph(icon, (if (on) c.onPrimaryContainer else c.onSurfaceVariant).copy(alpha = if (enabled) 1f else .38f), 20.dp, description = description)
    }
}

/** The PC's screens by where they stand; nothing with only one. */
@Composable
private fun MonitorSwitch(monitors: PcMonitors?, onPick: (PcMonitor) -> Unit) {
    if (monitors?.next == null) return
    val c = MaterialTheme.colorScheme
    Row(Modifier.height(42.dp).clip(HubShape.pill).background(c.surfaceContainer.copy(alpha = .92f)).padding(3.dp)) {
        monitors.list.forEach { monitor ->
            val on = monitor.name == monitors.current
            Box(Modifier.fillMaxHeight().clip(HubShape.pill).background(if (on) c.primaryContainer else Color.Transparent)
                .selectable(on, role = Role.Tab) { if (!on) onPick(monitor) }.semantics { contentDescription = "${monitor.label} screen" }
                .padding(horizontal = 14.dp), contentAlignment = Alignment.Center) {
                Text(monitor.label, style = MaterialTheme.typography.labelLarge, color = if (on) c.onPrimaryContainer else c.onSurfaceVariant, maxLines = 1)
            }
        }
    }
}

/** What is left of the controls while they are away: a small bar that brings them back. */
@Composable
private fun Handle(modifier: Modifier, upright: Boolean, onClick: () -> Unit) {
    Box(modifier.size(if (upright) 32.dp else 120.dp, if (upright) 120.dp else 32.dp)
        .clickable(remember { androidx.compose.foundation.interaction.MutableInteractionSource() }, null, onClickLabel = "Show the controls", role = Role.Button, onClick = onClick)
        .semantics { contentDescription = "Controls" }, contentAlignment = Alignment.Center) {
        Box(Modifier.size(if (upright) 5.dp else 44.dp, if (upright) 44.dp else 5.dp).clip(CircleShape).background(Color.Black.copy(alpha = .35f)).padding(1.dp)
            .clip(CircleShape).background(Color.White.copy(alpha = .55f)))
    }
}

/** The one line over a live picture: something failed, or the stream is poor. */
@Composable
private fun Notice(ui: RemoteUi, modifier: Modifier) {
    val text = ui.notice ?: ui.poor?.takeIf { ui.state == PcState.Online }?.let { "Slow connection, $it" }
    AnimatedVisibility(text != null, modifier, fadeIn(HubMotion.fade()), fadeOut(HubMotion.fadeOut())) {
        Row(Modifier.clip(HubShape.pill).background(MaterialTheme.colorScheme.surfaceContainer.copy(alpha = .92f)).padding(horizontal = 12.dp, vertical = 7.dp),
            verticalAlignment = Alignment.CenterVertically) {
            HubDot(HubTone.Warn, size = 7.dp)
            Text(text.orEmpty(), Modifier.padding(start = 8.dp), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurface, maxLines = 1)
        }
    }
}

@Composable
private fun ShortcutPanel(ui: RemoteUi, actions: RemoteActions, modifier: Modifier) {
    Column(modifier.clip(HubShape.card).background(MaterialTheme.colorScheme.surfaceContainer)) {
        Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Text("Shortcuts", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurface)
            HubIconButton(Glyphs.Close, "Close shortcuts") { actions.shortcuts(false) }
        }
        ShortcutChoices(ui.arch, ui.superName, ui.enabled, Modifier.weight(1f).verticalScroll(rememberScrollState())
            .padding(start = 12.dp, end = 12.dp, bottom = 14.dp), actions.shortcut)
    }
}
