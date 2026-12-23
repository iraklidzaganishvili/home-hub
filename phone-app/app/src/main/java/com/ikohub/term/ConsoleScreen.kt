package com.ikohub.term

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.ikohub.HttpStatusException
import com.ikohub.HubApi
import com.ikohub.HubConfig
import com.ikohub.ui.kit.*
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

/** Targets the phone must never offer, even if a PC config listed them (the reference app is not the user's). */
private val BLOCKED_TARGETS = setOf("guest-arch", "arch", "guest")

internal fun visibleTargets(targets: List<TermTargetInfo>) = targets.filter { it.id.lowercase() !in BLOCKED_TARGETS }

/** True when [id] may ever be offered as a console from the phone (never the reference app). */
internal fun consoleAllowed(id: String) = id.lowercase() !in BLOCKED_TARGETS

/** The console to show when a console is asked for [target]: the newest running one on it, or null (open a new one). */
internal fun consoleFor(consoles: List<TermConsole>, target: String): String? = consoles.lastOrNull { it.target == target }?.id

/** Tab label for a console: the target's display name, numbered when several share one target. */
internal fun consoleLabels(consoles: List<TermConsole>, targets: List<TermTargetInfo>): List<String> {
    val names = targets.associate { it.id to it.name }
    val seen = mutableMapOf<String, Int>()
    val totals = consoles.groupingBy { it.target }.eachCount()
    return consoles.map { c ->
        val n = (seen[c.target] ?: 0) + 1
        seen[c.target] = n
        val name = names[c.target] ?: c.target
        if ((totals[c.target] ?: 0) > 1) "$name $n" else name
    }
}

/**
 * Shells on the PC's fixed targets (laptop, pi, the PC itself), one tab each. Consoles keep running on the PC when
 * the phone leaves; they are listed again on return. [foreground] false pauses network work like the other screens.
 * [initialTarget] (a machine's Terminal button) selects that target's newest console on the first load, or opens one
 * there if none runs; ignored if the PC doesn't offer it.
 */
@Composable
internal fun ConsoleScreen(config: HubConfig, foreground: Boolean, modifier: Modifier = Modifier, initialTarget: String? = null, onBack: () -> Unit) {
    val api = remember(config) { HubApi(config) }
    val termApi = remember(api) { TermApi(api) }
    val scope = rememberCoroutineScope()
    var targets by remember(config) { mutableStateOf<List<TermTargetInfo>>(emptyList()) }
    var consoles by remember(config) { mutableStateOf<List<TermConsole>>(emptyList()) }
    var selected by remember(config) { mutableStateOf<String?>(null) }
    var error by remember(config) { mutableStateOf<String?>(null) }
    var loaded by remember(config) { mutableStateOf(false) }
    var busy by remember(config) { mutableStateOf(false) }
    var pendingTarget by remember(config, initialTarget) { mutableStateOf(initialTarget?.takeIf(::consoleAllowed)) }

    /** Opens a console on [target]; false (with the error shown) when the PC refused or couldn't be reached. */
    suspend fun open(target: String): Boolean {
        busy = true
        return try {
            val c = termApi.create(target)
            consoles = consoles + c
            selected = c.id
            error = null
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            error = consoleError(e)
            false
        } finally {
            busy = false
        }
    }

    suspend fun refresh() {
        try {
            targets = visibleTargets(termApi.targets())
            val allowed = targets.map { it.id }.toSet()
            consoles = termApi.consoles().filter { it.target in allowed }
            if (selected !in consoles.map { it.id }) selected = consoles.lastOrNull()?.id
            error = null
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            error = consoleError(e)
            return
        } finally {
            loaded = true
        }
        val want = pendingTarget ?: return
        pendingTarget = null
        if (targets.none { it.id == want }) return
        val running = consoleFor(consoles, want)
        // A failed open keeps the target pending, so Retry (which refreshes) tries opening it again.
        if (running != null) selected = running else if (!open(want)) pendingTarget = want
    }

    LaunchedEffect(config, foreground) { if (foreground) refresh() }

    val current = consoles.firstOrNull { it.id == selected } ?: consoles.firstOrNull()
    ConsoleFrame(ConsoleUi(targets, consoles, current?.id, loaded, busy, error, pendingTarget), modifier, onBack, onSelect = { selected = it },
        onOpen = { target ->
            busy = true
            scope.launch { open(target) }
        },
        onClose = { id ->
            busy = true
            scope.launch {
                try {
                    termApi.close(id)
                    consoles = consoles.filter { it.id != id }
                    if (selected == id) selected = consoles.lastOrNull()?.id
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    error = consoleError(e)
                } finally {
                    busy = false
                }
            }
        },
        onRetry = { scope.launch { refresh() } }) { id ->
        if (foreground) TerminalPane(TermTarget.Console(id), api, Modifier.fillMaxSize())
    }
}

/** A failed console request in words the user can act on. */
internal fun consoleError(e: Throwable): String = when {
    e is HttpStatusException && e.code == 404 -> "The PC doesn't offer terminals right now."
    e is HttpStatusException && e.code == 401 -> "The PC refused the app's token. Check it in Settings."
    e is HttpStatusException -> "The PC couldn't do that. Try again."
    e is IOException -> "The PC isn't answering. Every terminal runs on it, so it has to be on."
    else -> "That didn't work. Try again."
}

/** [current] is the console on screen; [opening] a target asked for but not open yet. */
internal data class ConsoleUi(val targets: List<TermTargetInfo>, val consoles: List<TermConsole>, val current: String?, val loaded: Boolean,
    val busy: Boolean = false, val error: String? = null, val opening: String? = null)

/**
 * The terminal's frame: one bar (back, a tab per open console, new, close), everything below it is the terminal.
 * With no console open it offers the machines one can be opened on.
 */
@Composable
internal fun ConsoleFrame(ui: ConsoleUi, modifier: Modifier = Modifier, onBack: () -> Unit, onSelect: (String) -> Unit, onOpen: (String) -> Unit,
    onClose: (String) -> Unit, onRetry: () -> Unit, terminal: @Composable (String) -> Unit) {
    val c = MaterialTheme.colorScheme
    var adding by remember { mutableStateOf(false) }
    var more by remember { mutableStateOf(false) }
    // The keyboard pushes the key row up instead of covering it.
    Column(modifier.fillMaxSize().background(c.background).imePadding()) {
        Row(Modifier.fillMaxWidth().height(56.dp).padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            HubIconButton(Glyphs.ArrowLeft, "Back to Machines", onClick = onBack)
            if (ui.consoles.isEmpty()) Text("Terminal", Modifier.weight(1f).padding(start = 4.dp), style = MaterialTheme.typography.headlineSmall, color = c.onBackground)
            else {
                val labels = remember(ui.consoles, ui.targets) { consoleLabels(ui.consoles, ui.targets) }
                Row(Modifier.weight(1f).horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    ui.consoles.forEachIndexed { i, console ->
                        val on = console.id == ui.current
                        val view = remember(console.id) { BringIntoViewRequester() }
                        LaunchedEffect(on) { if (on) view.bringIntoView() }
                        HubChip(labels[i], on, Modifier.bringIntoViewRequester(view)) { onSelect(console.id) }
                    }
                }
                Box {
                    HubIconButton(Glyphs.Plus, "New terminal", enabled = !ui.busy && ui.targets.isNotEmpty()) { adding = true }
                    DropdownMenu(adding, { adding = false }, shape = HubShape.well, containerColor = c.surfaceContainerHigh) {
                        ui.targets.forEach { t ->
                            DropdownMenuItem(onClick = { adding = false; onOpen(t.id) }, text = {
                                Column {
                                    Text("New on ${t.name}", style = MaterialTheme.typography.bodyLarge)
                                    t.problem?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = HubTone.Warn.color) }
                                }
                            })
                        }
                    }
                }
                Box {
                    HubIconButton(Glyphs.More, "More", enabled = !ui.busy) { more = true }
                    DropdownMenu(more, { more = false }, shape = HubShape.well, containerColor = c.surfaceContainerHigh) {
                        val name = labels.getOrNull(ui.consoles.indexOfFirst { it.id == ui.current })
                        DropdownMenuItem(text = { Text("Close ${name ?: "terminal"}", style = MaterialTheme.typography.bodyLarge) },
                            leadingIcon = { Glyph(Glyphs.Close, c.onSurfaceVariant, 18.dp) }, onClick = { more = false; ui.current?.let(onClose) })
                    }
                }
            }
        }
        if (ui.error != null && ui.consoles.isNotEmpty()) HubNotice(ui.error, Modifier.padding(start = 12.dp, end = 12.dp, bottom = 8.dp), action = "Retry", onAction = onRetry)
        val stage = when {
            ui.current != null -> "c:${ui.current}"
            ui.error != null -> "error"
            !ui.loaded || ui.busy -> "loading"
            else -> "start"
        }
        AnimatedContent(stage, Modifier.weight(1f).fillMaxWidth(), transitionSpec = { fadeIn(HubMotion.fade()) togetherWith fadeOut(HubMotion.fadeOut()) },
            label = "console") { at ->
            when {
                at.startsWith("c:") -> terminal(at.drop(2))
                at == "error" -> HubEmpty(Glyphs.Terminal, "No terminal", Modifier.padding(top = 60.dp), ui.error, HubTone.Warn, "Try again", onRetry)
                at == "loading" -> Opening(ui.targets.firstOrNull { it.id == ui.opening }?.name ?: ui.opening)
                else -> StartList(ui.targets, onOpen)
            }
        }
    }
}

@Composable
private fun Opening(name: String?) = Row(Modifier.fillMaxSize().padding(start = 20.dp, top = 12.dp)) {
    HubDot(HubTone.Accent, Modifier.padding(top = 6.dp), live = true)
    Spacer(Modifier.width(10.dp))
    Text(if (name == null) "Looking for open terminals" else "Opening $name", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
private fun StartList(targets: List<TermTargetInfo>, onOpen: (String) -> Unit) {
    if (targets.isEmpty()) return HubEmpty(Glyphs.Terminal, "No terminals here", Modifier.padding(top = 60.dp), "The PC doesn't offer a terminal on any machine right now.")
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = HubSpace.gutter)) {
        HubSection("Open one on")
        HubGroup {
            targets.forEachIndexed { i, t ->
                HubRow(t.name, subtitle = t.problem ?: "Ready", place = if (i == 0) RowPlace.First else RowPlace.Middle, onClick = { onOpen(t.id) },
                    subtitleColor = if (t.ready) MaterialTheme.colorScheme.onSurfaceVariant else HubTone.Warn.color, subtitleLines = 2,
                    leading = { HubTile(when (t.id) { "pc" -> Glyphs.Monitor; "laptop" -> Glyphs.Laptop; else -> Glyphs.Server }) },
                    trailing = { Glyph(Glyphs.Chevron, MaterialTheme.colorScheme.onSurfaceVariant, 18.dp) })
            }
        }
    }
}
