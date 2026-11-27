package com.ikohub.term

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AssistChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.PrimaryScrollableTabRow
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
import com.ikohub.HubApi
import com.ikohub.HubConfig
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
 * Console tab: shells on the PC's fixed targets (laptop, pi, pc's PowerShell), one terminal tab each.
 * Consoles keep running on the PC when the phone leaves; they are listed again on return. [foreground] false
 * pauses network work like the other screens. [initialTarget] (Machines' Terminal button) selects that target's newest
 * console on the first load, or opens one there if none runs; ignored if the PC doesn't offer it.
 */
@Composable
internal fun ConsoleScreen(config: HubConfig, foreground: Boolean, modifier: Modifier = Modifier, initialTarget: String? = null) {
    val api = remember(config) { HubApi(config) }
    val termApi = remember(api) { TermApi(api) }
    val scope = rememberCoroutineScope()
    var targets by remember(config) { mutableStateOf<List<TermTargetInfo>>(emptyList()) }
    var consoles by remember(config) { mutableStateOf<List<TermConsole>>(emptyList()) }
    var selected by remember(config) { mutableStateOf<String?>(null) }
    var error by remember(config) { mutableStateOf<String?>(null) }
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
            error = e.message ?: "Can't open a console."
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
            error = e.message ?: "Can't reach the PC."
            return
        }
        val want = pendingTarget ?: return
        pendingTarget = null
        if (targets.none { it.id == want }) return
        val running = consoleFor(consoles, want)
        // A failed open keeps the target pending, so Retry (which refreshes) tries opening it again.
        if (running != null) selected = running else if (!open(want)) pendingTarget = want
    }

    LaunchedEffect(config, foreground) { if (foreground) refresh() }

    Column(modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            for (t in targets) {
                AssistChip(enabled = !busy, onClick = {
                    busy = true
                    scope.launch { open(t.id) }
                }, label = { Text("+ ${t.name}") })
            }
        }
        error?.let {
            Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.weight(1f))
                TextButton(onClick = { scope.launch { refresh() } }) { Text("Retry") }
            }
        }
        if (consoles.isNotEmpty()) {
            val labels = consoleLabels(consoles, targets)
            val index = consoles.indexOfFirst { it.id == selected }.coerceAtLeast(0)
            PrimaryScrollableTabRow(selectedTabIndex = index, edgePadding = 8.dp) {
                consoles.forEachIndexed { i, c ->
                    Tab(selected = i == index, onClick = { selected = c.id }, text = { Text(labels[i]) })
                }
            }
        }
        val current = consoles.firstOrNull { it.id == selected } ?: consoles.firstOrNull()
        Box(Modifier.weight(1f).fillMaxWidth()) {
            if (current == null) {
                Text(if (targets.isEmpty()) "Consoles aren't available on the PC." else "Open a console above.",
                    modifier = Modifier.align(Alignment.Center), style = MaterialTheme.typography.bodyMedium)
            } else if (foreground) {
                TerminalPane(TermTarget.Console(current.id), api, Modifier.fillMaxSize())
            }
        }
        if (current != null) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp), horizontalArrangement = Arrangement.End) {
                TextButton(enabled = !busy, onClick = {
                    busy = true
                    scope.launch {
                        try {
                            termApi.close(current.id)
                            consoles = consoles.filter { it.id != current.id }
                            selected = consoles.lastOrNull()?.id
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            error = e.message ?: "Can't close the console."
                        } finally {
                            busy = false
                        }
                    }
                }) { Text("Close console") }
            }
        }
    }
}
