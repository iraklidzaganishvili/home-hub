package com.ikohub.machines

import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.activity.compose.BackHandler
import androidx.compose.runtime.saveable.rememberSaveable
import com.ikohub.HubConfig
import com.ikohub.ui.HubRefresh
import com.ikohub.ui.HubRefreshGate
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import com.ikohub.term.ConsoleScreen
import kotlinx.coroutines.delay

internal const val MachinesRefreshMs = 5_000L

/** Status colours, tuned for the warm dark theme. */
private object ToneColors {
    val ok = Color(0xFF8FD3A4)
    val warn = Color(0xFFF2C46D)
    val bad = Color(0xFFFF8E7E)
}

@Composable
private fun Tone.color(normal: Color = MaterialTheme.colorScheme.onSurface): Color = when (this) {
    Tone.Normal -> normal
    Tone.Ok -> ToneColors.ok
    Tone.Warn -> ToneColors.warn
    Tone.Bad -> ToneColors.bad
    Tone.Idle -> MaterialTheme.colorScheme.onSurfaceVariant
}

/** Numbers line up in columns. */
private val Tabular = TextStyle(fontFeatureSettings = "tnum")

private val LabelWidth = 84.dp

/** Shown while the tab is visible; the poll loop ends when this leaves composition or the app pauses. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun MachinesScreen(config: HubConfig, foreground: Boolean) {
    val api = remember(config) { MachinesApi(config) }
    var machines by remember { mutableStateOf<List<Machine>>(emptyList()) }
    var loaded by remember { mutableStateOf(false) }
    var expanded by remember { mutableStateOf(setOf<String>()) }
    var now by remember { mutableLongStateOf(System.currentTimeMillis() / 1000) }
    // The machine whose Terminal is open (its console target); null = the machine list.
    var terminalFor by rememberSaveable { mutableStateOf<String?>(null) }

    terminalFor?.let { target ->
        BackHandler { terminalFor = null }
        MachineTerminal(config, foreground, target) { terminalFor = null }
        return
    }

    // One reload for the 5 s loop and the pull: a pull never restarts the loop or overlaps a fetch.
    val gate = remember(api) {
        HubRefreshGate {
            machines = api.refresh(machines)
            now = System.currentTimeMillis() / 1000
            loaded = true
        }
    }
    LaunchedEffect(api, foreground) {
        if (!foreground) return@LaunchedEffect
        while (true) {
            gate.reload()
            delay(MachinesRefreshMs)
        }
    }

    HubRefresh(gate, enabled = foreground) {
        if (!loaded) {
            // Scrollable so the first-load screen can be pulled too; at least the viewport tall so it stays centred.
            BoxWithConstraints(Modifier.fillMaxSize()) {
                Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).heightIn(min = maxHeight),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(10.dp, Alignment.CenterVertically)) {
                    CircularProgressIndicator()
                    Text("Checking machines…", color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        } else {
            MachinesList(machines, expanded, now, onTerminal = { terminalFor = it }) { id ->
                expanded = if (id in expanded) expanded - id else expanded + id
            }
        }
    }
}

/** Full-tab console on one machine (the shared Console feature), with a way back to the list. */
@Composable
private fun MachineTerminal(config: HubConfig, foreground: Boolean, target: String, onBack: () -> Unit) {
    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = onBack) { Text("‹ Machines") }
            Text("Terminal · $target", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.primary)
        }
        key(target) { ConsoleScreen(config, foreground, Modifier.weight(1f), initialTarget = target) }
    }
}

@Composable
internal fun MachinesList(machines: List<Machine>, expanded: Set<String>, now: Long,
                          onTerminal: ((String) -> Unit)? = null, onToggle: (String) -> Unit) {
    LazyColumn(contentPadding = PaddingValues(start = 12.dp, top = 8.dp, end = 12.dp, bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)) {
        items(machines, key = Machine::id) { machine ->
            val target = consoleTarget(machine)
            MachineCard(machine, machine.id in expanded, now,
                onTerminal = if (target != null && onTerminal != null) ({ onTerminal(target) }) else null) { onToggle(machine.id) }
        }
        item {
            Text("Updates every ${MachinesRefreshMs / 1000} s while this tab is open.",
                Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp), style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun MachineCard(machine: Machine, open: Boolean, now: Long, onTerminal: (() -> Unit)?, onToggle: () -> Unit) {
    val stats = machine.stats
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    val chevron by animateFloatAsState(if (open) 180f else 0f, label = "chevron")
    Surface(Modifier.fillMaxWidth().animateContentSize(), shape = RoundedCornerShape(20.dp),
        color = MaterialTheme.colorScheme.surfaceContainer) {
        Column(Modifier.alpha(if (machine.stale) 0.7f else 1f)) {
            Column(Modifier.fillMaxWidth().clickable(onClick = onToggle).padding(horizontal = 16.dp, vertical = 14.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Row(Modifier.heightIn(min = 28.dp), verticalAlignment = Alignment.CenterVertically) {
                    Dot(when {
                        !machine.online -> Tone.Bad
                        machine.stale || machine.error != null -> Tone.Warn
                        else -> Tone.Ok
                    }.color())
                    Text(machine.name, Modifier.padding(start = 10.dp), style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold, maxLines = 1)
                    Text(machine.role, Modifier.weight(1f).padding(start = 8.dp), style = MaterialTheme.typography.bodySmall,
                        color = muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(headerStatus(machine), Modifier.padding(start = 8.dp), style = MaterialTheme.typography.labelLarge.merge(Tabular),
                        color = if (machine.stale) Tone.Warn.color() else muted, maxLines = 1)
                    Text("▾", Modifier.padding(start = 8.dp).graphicsLayer { rotationZ = chevron }, color = muted,
                        style = MaterialTheme.typography.titleMedium)
                }
                if (machine.online && stats != null) {
                    val head = headStats(stats)
                    if (head.isNotEmpty()) Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                        head.forEach { HeadMeter(it, Modifier.weight(1f)) }
                    }
                }
                issueLine(machine)?.let { (text, tone) ->
                    Text(text, style = MaterialTheme.typography.bodyMedium, color = tone.color(muted),
                        maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
            }
            onTerminal?.let { TerminalButton(machine.name, it) }
            if (open) {
                Column(Modifier.padding(start = 12.dp, end = 12.dp, bottom = 14.dp),
                    verticalArrangement = Arrangement.spacedBy(16.dp)) {
                    detailSections(machine, now).forEach { section -> key(section.title) { Section(section) } }
                }
            }
        }
    }
}

/** "›_ Terminal" in the style of the section fold rows: primary label on a rounded tappable strip. */
@Composable
private fun TerminalButton(name: String, onClick: () -> Unit) {
    Row(Modifier.fillMaxWidth().padding(start = 12.dp, end = 12.dp, bottom = 12.dp).heightIn(min = 40.dp)
        .clip(RoundedCornerShape(14.dp)).background(MaterialTheme.colorScheme.surfaceContainerHigh)
        .clickable(onClickLabel = "Open a terminal on $name", onClick = onClick).padding(horizontal = 14.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Text("›_", style = MaterialTheme.typography.labelLarge.merge(Tabular), fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.primary)
        Text("Terminal", Modifier.weight(1f).padding(start = 10.dp), style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.primary)
        Text("›", color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.titleMedium)
    }
}

@Composable
private fun Dot(color: Color, size: Int = 10) {
    Box(Modifier.size(size.dp).clip(CircleShape).background(color))
}

/** Collapsed-card stat: "CPU    11%" over a thin bar. */
@Composable
private fun HeadMeter(stat: HeadStat, modifier: Modifier = Modifier) {
    Column(modifier, verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(verticalAlignment = Alignment.Bottom) {
            Text(stat.label, Modifier.weight(1f), style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
            Text(stat.value, style = MaterialTheme.typography.titleSmall.merge(Tabular), fontWeight = FontWeight.SemiBold,
                color = levelTone(stat.fraction).color())
        }
        Bar(stat.fraction, 4)
    }
}

@Composable
private fun Bar(fraction: Double, height: Int = 6) {
    val f = fraction.toFloat().coerceIn(0f, 1f)
    Box(Modifier.fillMaxWidth().height(height.dp).clip(CircleShape).background(MaterialTheme.colorScheme.surfaceVariant)) {
        if (f > 0f) Box(Modifier.fillMaxWidth(f).fillMaxHeight().clip(CircleShape)
            .background(levelTone(fraction).color(MaterialTheme.colorScheme.primary)))
    }
}

@Composable
private fun Section(section: DetailSection) {
    var showFolded by remember { mutableStateOf(false) }
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(Modifier.padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(section.title, Modifier.weight(1f), style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.primary)
            section.summary?.let {
                Text(it, style = MaterialTheme.typography.labelMedium.merge(Tabular),
                    color = section.summaryTone.color(MaterialTheme.colorScheme.onSurfaceVariant))
            }
        }
        Surface(shape = RoundedCornerShape(14.dp), color = MaterialTheme.colorScheme.surfaceContainerHigh) {
            Column(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)) {
                section.rows.forEach { DetailLine(it) }
                if (showFolded) section.folded.forEach { DetailLine(it) }
                section.foldLabel?.takeIf { section.folded.isNotEmpty() }?.let { label ->
                    Row(Modifier.fillMaxWidth().heightIn(min = 36.dp).clip(RoundedCornerShape(8.dp))
                        .clickable { showFolded = !showFolded }, verticalAlignment = Alignment.CenterVertically) {
                        Text(if (showFolded) "Hide $label" else "Show $label", Modifier.weight(1f),
                            style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
                        Text(if (showFolded) "▴" else "▾", color = MaterialTheme.colorScheme.primary)
                    }
                }
            }
        }
    }
}

@Composable
private fun Label(text: String) {
    Text(text, Modifier.width(LabelWidth).padding(end = 8.dp), style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun DetailLine(row: DetailRow) {
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    val body = MaterialTheme.typography.bodyMedium.merge(Tabular)
    when (row) {
        is InfoRow -> Row {
            Label(row.label)
            Text(row.value, Modifier.weight(1f), style = body, color = row.tone.color(), maxLines = 2,
                overflow = TextOverflow.Ellipsis)
        }
        is MeterRow -> Row {
            Label(row.label)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                Row {
                    Text(row.value, Modifier.weight(1f), style = body, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(row.percent, style = body, fontWeight = FontWeight.SemiBold, color = levelTone(row.fraction).color())
                }
                Bar(row.fraction)
            }
        }
        is ChipsRow -> Row {
            Label(row.label)
            FlowRow(Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)) {
                row.chips.forEach { chip ->
                    Text(chip.text, Modifier.clip(RoundedCornerShape(8.dp)).background(MaterialTheme.colorScheme.surfaceVariant)
                        .padding(horizontal = 8.dp, vertical = 3.dp),
                        style = MaterialTheme.typography.labelMedium.merge(Tabular), color = chip.tone.color())
                }
            }
        }
        is StatusItem -> Row(verticalAlignment = Alignment.CenterVertically) {
            Dot(row.tone.color(), 8)
            Text(row.title, Modifier.weight(1f).padding(start = 10.dp), style = MaterialTheme.typography.bodyMedium,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(row.detail, Modifier.padding(start = 8.dp).widthIn(max = 170.dp), style = MaterialTheme.typography.bodySmall,
                color = if (row.tone == Tone.Bad) row.tone.color() else muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        is ListRow -> Row {
            Text(row.title, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium, maxLines = 1,
                overflow = TextOverflow.Ellipsis)
            Text(row.detail, Modifier.padding(start = 8.dp), style = body, color = muted, maxLines = 1)
        }
        is SubHeading -> Text(row.text, style = MaterialTheme.typography.labelMedium, color = muted)
    }
}
