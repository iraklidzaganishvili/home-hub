package com.ikohub.control

import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.draw.clip
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.ikohub.ModifierKey
import com.ikohub.ui.kit.Glyph
import com.ikohub.ui.kit.Glyphs
import com.ikohub.ui.kit.HubMotion
import com.ikohub.ui.kit.HubShape
import com.ikohub.ui.kit.hubPress
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** How a modifier is held: for the next key only, or until it is tapped again. */
internal enum class Latch { Once, Locked }

/** Ctrl, Alt, Shift and Super on a phone: a tap holds one for the next key, a quick second tap locks it, a tap frees it. */
@Stable
internal class StickyMods {
    var held by mutableStateOf<Map<ModifierKey, Latch>>(emptyMap())
        private set
    private var last: ModifierKey? = null
    private var lastAt = 0L

    fun tap(key: ModifierKey, nowMs: Long) {
        held = when (held[key]) {
            null -> held + (key to Latch.Once)
            Latch.Once -> if (last == key && nowMs - lastAt <= LockTapMs) held + (key to Latch.Locked) else held - key
            Latch.Locked -> held - key
        }
        last = key
        lastAt = nowMs
    }

    /** A key was sent with them: the ones held for one key are done. */
    fun used() { if (held.containsValue(Latch.Once)) held = held.filterValues { it == Latch.Locked } }

    companion object { const val LockTapMs = 400L }
}

/** A key on the key rows: what it says and the pc-agent key name it sends. */
private class Cap(val key: String, val label: String? = null, val icon: Glyphs? = null, val spoken: String = label ?: key, val repeats: Boolean = false)

private val edit = listOf(
    Cap("Left", icon = Glyphs.ArrowLeft, spoken = "Left arrow", repeats = true), Cap("Up", icon = Glyphs.Up, spoken = "Up arrow", repeats = true),
    Cap("Down", icon = Glyphs.Down, spoken = "Down arrow", repeats = true), Cap("Right", icon = Glyphs.ArrowRight, spoken = "Right arrow", repeats = true),
    Cap("Back", "Bksp", spoken = "Backspace", repeats = true), Cap("Del", "Del", spoken = "Delete", repeats = true), Cap("Enter", "Enter"))
private val jump = listOf(Cap("Home", "Home"), Cap("End", "End"), Cap("PgUp", "PgUp", spoken = "Page up", repeats = true),
    Cap("PgDn", "PgDn", spoken = "Page down", repeats = true), Cap("Ins", "Ins", spoken = "Insert"), Cap("PrtSc", "Print", spoken = "Print screen"),
    Cap("Menu", "Menu"))
private val functions = (1..12).map { Cap("F$it", "F$it") }

private val CapHeight = 42.dp
private val CapGap = 5.dp

/**
 * The keys a phone keyboard lacks. Portrait: two rows of seven that fit without scrolling; [wide] (landscape): one row.
 * "Fn" swaps in F1 to F12 and the jump keys.
 */
@Composable
internal fun KeyRows(mods: StickyMods, superName: String, enabled: Boolean, wide: Boolean, onKey: (String) -> Unit,
    modifier: Modifier = Modifier, more: Boolean = false) {
    var fn by remember { mutableStateOf(more) }
    val now = { android.os.SystemClock.uptimeMillis() }
    @Composable fun key(cap: Cap, m: Modifier) = KeyCap(cap.label, cap.spoken, m, cap.icon, enabled, cap.repeats) { onKey(cap.key) }
    @Composable fun modifiers(m: Modifier) = ModifierKey.entries.forEach { key ->
        KeyCap(if (key == ModifierKey.Win) superName else key.label, if (key == ModifierKey.Win) superName else key.label, m, latch = mods.held[key],
            sticky = true, enabled = enabled) { mods.tap(key, now()) }
    }
    @Composable fun swap(m: Modifier) = KeyCap("Fn", if (fn) "Main keys" else "More keys", m, latch = if (fn) Latch.Once else null, enabled = enabled) { fn = !fn }
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(CapGap)) {
        if (wide) Row(horizontalArrangement = Arrangement.spacedBy(CapGap)) {
            if (fn) Row(Modifier.weight(1f).horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(CapGap)) {
                (functions + jump).forEach { key(it, Modifier.width(52.dp)) }
            } else {
                key(Cap("Esc", "Esc", spoken = "Escape"), Modifier.weight(1f)); key(Cap("Tab", "Tab"), Modifier.weight(1f))
                modifiers(Modifier.weight(1f))
                edit.forEach { key(it, Modifier.weight(1f)) }
            }
            swap(Modifier.width(48.dp))
        } else {
            Row(horizontalArrangement = Arrangement.spacedBy(CapGap)) {
                if (fn) Row(Modifier.weight(1f).horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(CapGap)) {
                    functions.forEach { key(it, Modifier.width(44.dp)) }
                } else Row(Modifier.weight(6f), horizontalArrangement = Arrangement.spacedBy(CapGap)) {
                    key(Cap("Esc", "Esc", spoken = "Escape"), Modifier.weight(1f)); key(Cap("Tab", "Tab"), Modifier.weight(1f))
                    modifiers(Modifier.weight(1f))
                }
                swap(if (fn) Modifier.width(44.dp) else Modifier.weight(1f))
            }
            Row(horizontalArrangement = Arrangement.spacedBy(CapGap)) { (if (fn) jump else edit).forEach { key(it, Modifier.weight(1f)) } }
        }
    }
}

/** One key. A held modifier is filled; a locked one is brighter and carries a dot. */
@Composable
private fun KeyCap(label: String?, spoken: String, modifier: Modifier, icon: Glyphs? = null, enabled: Boolean = true, repeats: Boolean = false,
    latch: Latch? = null, sticky: Boolean = false, onPress: () -> Unit) {
    val c = MaterialTheme.colorScheme
    val haptics = LocalHapticFeedback.current
    val scale = LocalDensity.current.fontScale
    val fill by animateColorAsState(when (latch) { Latch.Locked -> c.primary; Latch.Once -> c.primaryContainer; null -> c.surfaceContainerHigh },
        HubMotion.fade(), label = "cap")
    val ink = when (latch) { Latch.Locked -> c.onPrimary; Latch.Once -> c.onPrimaryContainer; null -> c.onSurface }.copy(alpha = if (enabled) 1f else .38f)
    fun press() { haptics.performHapticFeedback(HapticFeedbackType.KeyboardTap); onPress() }
    Box(modifier.height(CapHeight).let { if (repeats) it.keyRepeat(enabled, ::press) else it.hubPress(HubShape.well, enabled, onClick = ::press) }
        .clip(HubShape.well).background(if (enabled) fill else fill.copy(alpha = .5f))
        .semantics {
            contentDescription = spoken
            if (sticky) stateDescription = when (latch) { Latch.Once -> "On for the next key"; Latch.Locked -> "Locked"; null -> "Off" }
        }, contentAlignment = Alignment.Center) {
        if (icon != null) Glyph(icon, ink, 18.dp)
        // Caps are as wide as the phone allows, so their words grow only a little with the phone's text size.
        else Text(label.orEmpty(), style = MaterialTheme.typography.labelMedium.let { it.copy(fontSize = it.fontSize * (minOf(scale, 1.1f) / scale)) }, color = ink, maxLines = 1, softWrap = false)
        if (latch == Latch.Locked) Box(Modifier.align(Alignment.BottomCenter).padding(bottom = 5.dp).size(4.dp).clip(CircleShape).background(ink))
    }
}

/** Sends once on a tap; held down, it repeats like a real key. A drag that scrolls the row sends nothing. */
private fun Modifier.keyRepeat(enabled: Boolean, press: () -> Unit): Modifier = composed {
    val current by rememberUpdatedState(press)
    val scope = rememberCoroutineScope()
    if (!enabled) return@composed this
    semantics { role = Role.Button; onClick { current(); true } }.pointerInput(Unit) {
        awaitEachGesture {
            awaitFirstDown()
            var job: Job? = null
            try {
                job = scope.launch {
                    delay(viewConfiguration.longPressTimeoutMillis)
                    while (true) { current(); delay(55) }
                }
                val started = currentEvent.changes.first().uptimeMillis
                val up = waitForUpOrCancellation()
                if (up != null && up.uptimeMillis - started < viewConfiguration.longPressTimeoutMillis) current()
                up?.consume()
            } finally { job?.cancel() }
        }
    }
}

// ---------------------------------------------------------------- shortcuts

/** A key combination of the PC under the name of what it does. */
internal data class Shortcut(val label: String, val key: String, val mods: Set<ModifierKey> = emptySet()) {
    fun keys(superName: String): String = (ModifierKey.entries.sortedBy { listOf(ModifierKey.Win, ModifierKey.Ctrl, ModifierKey.Alt, ModifierKey.Shift).indexOf(it) }
        .filter { it in mods }.map { if (it == ModifierKey.Win) superName else it.label } +
        (key.takeIf { it.length > 1 } ?: key.uppercase())).joinToString(" ")
}

internal class ShortcutSet(val title: String, val items: List<Shortcut>)

private val W = ModifierKey.Win
private val C = ModifierKey.Ctrl
private val A = ModifierKey.Alt
private val S = ModifierKey.Shift

/** Workspace [n] (1 to 10) of the focused screen, or the window sent there. */
internal fun workspace(n: Int, move: Boolean) = Shortcut("Workspace $n", "${n % 10}", if (move) setOf(W, S) else setOf(W))

private val editing = ShortcutSet("Editing", listOf(Shortcut("Copy", "c", setOf(C)), Shortcut("Paste", "v", setOf(C)), Shortcut("Cut", "x", setOf(C)),
    Shortcut("Undo", "z", setOf(C)), Shortcut("Redo", "z", setOf(C, S)), Shortcut("Select all", "a", setOf(C)), Shortcut("Find", "f", setOf(C)),
    Shortcut("Save", "s", setOf(C))))
private val browser = ShortcutSet("Browser", listOf(Shortcut("New tab", "t", setOf(C)), Shortcut("Close tab", "w", setOf(C)),
    Shortcut("Reopen tab", "t", setOf(C, S)), Shortcut("Next tab", "Tab", setOf(C)), Shortcut("Back", "Left", setOf(A)), Shortcut("Reload", "F5")))

/**
 * the user's own Hyprland binds (`~/.config/hypr/hyprland.lua`, 2026-12-21), so a change there needs one here. Left out on
 * purpose: Super+M (ends the session), Super+End (goes to Windows, in Power) and binds on keys the agent has no name for.
 */
internal val ArchShortcuts = listOf(
    ShortcutSet("Windows", listOf(Shortcut("Close", "q", setOf(W)), Shortcut("Fill screen", "f", setOf(W)), Shortcut("Full screen", "F11", setOf(W)),
        Shortcut("Float", "v", setOf(W)), Shortcut("Next window", "Tab", setOf(A)), Shortcut("Show desktop", "h", setOf(W)))),
    ShortcutSet("Focus", listOf(Shortcut("Left", "a", setOf(W)), Shortcut("Right", "d", setOf(W)), Shortcut("Up", "w", setOf(W)), Shortcut("Down", "s", setOf(W)),
        Shortcut("Left screen", "Left", setOf(W)), Shortcut("Right screen", "Right", setOf(W)))),
    ShortcutSet("Move window", listOf(Shortcut("Left", "a", setOf(W, S)), Shortcut("Right", "d", setOf(W, S)), Shortcut("Up", "w", setOf(W, S)),
        Shortcut("Left screen", "Left", setOf(W, S)), Shortcut("Right screen", "Right", setOf(W, S)))),
    ShortcutSet("Open", listOf(Shortcut("App menu", "Space", setOf(W)), Shortcut("Files", "e", setOf(W)), Shortcut("Clipboard", "v", setOf(W, S)),
        Shortcut("Screenshot", "s", setOf(W, S)), Shortcut("Notifications", "n", setOf(W)), Shortcut("Keep awake", "c", setOf(W, S)))),
    ShortcutSet("Terminal", listOf(Shortcut("Copy", "c", setOf(C, S)), Shortcut("Paste", "v", setOf(C, S)), Shortcut("Stop", "c", setOf(C)))),
    editing, browser)

internal val WindowsShortcuts = listOf(
    ShortcutSet("Windows", listOf(Shortcut("Start", "Win"), Shortcut("Task view", "Tab", setOf(W)), Shortcut("Next window", "Tab", setOf(A)),
        Shortcut("Close window", "F4", setOf(A)), Shortcut("Show desktop", "d", setOf(W)), Shortcut("Maximise", "Up", setOf(W)),
        Shortcut("Snap left", "Left", setOf(W)), Shortcut("Snap right", "Right", setOf(W)), Shortcut("Other screen", "Right", setOf(W, S)))),
    ShortcutSet("Open", listOf(Shortcut("Explorer", "e", setOf(W)), Shortcut("Clipboard", "v", setOf(W)), Shortcut("Screenshot", "s", setOf(W, S)),
        Shortcut("Settings", "i", setOf(W)), Shortcut("Run", "r", setOf(W)), Shortcut("Task manager", "Esc", setOf(C, S)))),
    editing, browser)

/** The shortcuts of the booted system, in the touchpad's place so the picture stays in view while they act. */
@Composable
internal fun ShortcutChoices(arch: Boolean, superName: String, enabled: Boolean, modifier: Modifier = Modifier, onSend: (Shortcut) -> Unit) {
    val haptics = LocalHapticFeedback.current
    val send = { s: Shortcut -> haptics.performHapticFeedback(HapticFeedbackType.KeyboardTap); onSend(s) }
    Column(modifier, verticalArrangement = Arrangement.spacedBy(6.dp)) {
        if (arch) {
            // One grid for both: going to a workspace, or sending the window there.
            var move by remember { mutableStateOf(false) }
            Row(Modifier.padding(start = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("Workspaces", Modifier.weight(1f), style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurface)
                Choice("Go there", !move) { move = false }
                Choice("Send window", move) { move = true }
            }
            Workspaces(enabled, move, send)
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                ShortcutCell(Shortcut("Previous", "Tab", setOf(W, S)), superName, enabled, Modifier.weight(1f), send)
                ShortcutCell(Shortcut("Next", "Tab", setOf(W)), superName, enabled, Modifier.weight(1f), send)
            }
        }
        (if (arch) ArchShortcuts else WindowsShortcuts).forEach { set ->
            Head(set.title)
            set.items.chunked(3).forEach { row ->
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    row.forEach { ShortcutCell(it, superName, enabled, Modifier.weight(1f), send) }
                    repeat(3 - row.size) { Box(Modifier.weight(1f)) }
                }
            }
        }
    }
}

@Composable
private fun Head(title: String) = Text(title, Modifier.padding(start = 4.dp, top = 8.dp, bottom = 1.dp).semantics { heading() },
    style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurface)

@Composable
private fun Choice(text: String, on: Boolean, onPick: () -> Unit) {
    val c = MaterialTheme.colorScheme
    Box(Modifier.height(40.dp).clip(HubShape.pill).selectable(on, role = Role.Tab, onClick = onPick).padding(vertical = 4.dp)
        .clip(HubShape.pill).background(if (on) c.primaryContainer else c.surfaceContainer).padding(horizontal = 12.dp), contentAlignment = Alignment.Center) {
        Text(text, style = MaterialTheme.typography.labelMedium, color = if (on) c.onPrimaryContainer else c.onSurfaceVariant, maxLines = 1)
    }
}

@Composable
private fun Workspaces(enabled: Boolean, move: Boolean, send: (Shortcut) -> Unit) = (1..10).chunked(5).forEach { row ->
    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        row.forEach { n ->
            Box(Modifier.weight(1f).height(CapHeight).hubPress(HubShape.well, enabled, label = if (move) "Send the window to workspace $n" else "Go to workspace $n") { send(workspace(n, move)) }
                .background(MaterialTheme.colorScheme.surfaceContainerHigh), contentAlignment = Alignment.Center) {
                Text("$n", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurface)
            }
        }
    }
}

@Composable
private fun ShortcutCell(s: Shortcut, superName: String, enabled: Boolean, modifier: Modifier, send: (Shortcut) -> Unit, height: Dp = 50.dp) {
    Column(modifier.height(height).hubPress(HubShape.well, enabled) { send(s) }.background(MaterialTheme.colorScheme.surfaceContainerHigh)
        .padding(horizontal = 10.dp), verticalArrangement = Arrangement.Center) {
        Text(s.label, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Text(s.keys(superName), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}
