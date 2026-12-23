package com.ikohub.machines

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyItemScope
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.ikohub.ui.HubClock
import com.ikohub.ui.kit.*

/** Everything one machine says about itself. [view] null = it was never heard of in this run of the app. */
@Composable
internal fun MachineDetail(view: DetailView?, id: String, history: Map<String, List<Sample>>, pc: PcView, wake: WakeState,
    actions: MachineActions, updates: UpdatesView? = null, clock: HubClock = remember { HubClock() }, onBack: () -> Unit) {
    var unfolded by rememberSaveable(id) { mutableStateOf(setOf<String>()) }
    var byMemory by rememberSaveable(id) { mutableStateOf(false) }
    Column(Modifier.fillMaxSize()) {
        BackHeader(view?.name ?: id, view?.line ?: "Checking…", "Back to Machines", onBack,
            view?.tone ?: HubTone.Neutral) {
            if (id == "pc" && pc.mode == PcMode.On && pc.canPower) HubIconButton(Glyphs.Power, "Power options", onClick = actions.power)
            if (id != "pc") view?.terminal?.let { HubIconButton(Glyphs.Terminal, "Terminal on ${view.name}") { actions.terminal(it) } }
        }
        if (view == null) {
            Column(Modifier.padding(horizontal = HubSpace.gutter), verticalArrangement = Arrangement.spacedBy(HubSpace.m)) {
                HubSkeleton(Modifier.fillMaxWidth().height(280.dp)); HubSkeleton(Modifier.fillMaxWidth().height(140.dp))
            }
            return@Column
        }
        val old = !view.online
        LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(start = HubSpace.gutter, end = HubSpace.gutter, top = 4.dp, bottom = HubSpace.xl)) {
            itemsIndexed(view.problems, key = { _, p -> p.key }, contentType = { _, _ -> "problem" }) { i, p ->
                ProblemRow(p, RowPlace.of(i, view.problems.size), hubItem(Modifier.padding(bottom = if (i == view.problems.lastIndex) HubSpace.l else 0.dp)))
            }
            if (id == "pc" && (pc.mode == PcMode.Off || pc.canControl || pc.canTerm || pc.note != null)) item("actions", "actions") {
                Column(hubItem(Modifier.padding(bottom = HubSpace.l))) { PcButtons(pc, wake, actions) }
            }
            if (updates != null) {
                item("updates", "updates") { UpdatesCard(updates, clock, actions, hubItem()) }
                packages(updates, unfolded) { unfolded = if (it in unfolded) unfolded - it else unfolded + it }
                if (view.meters.isNotEmpty()) title("Right now")
            }
            itemsIndexed(view.meters, key = { _, m -> "m/${m.key}" }, contentType = { _, _ -> "meter" }) { i, m ->
                MeterRow(m, history[m.key].orEmpty(), RowPlace.of(i, view.meters.size), hubItem().dimmed(old))
            }
            if (view.temps.isNotEmpty()) {
                title("Sensors")
                item("temps", "temps") { Temps(view.temps, hubItem().dimmed(old)) }
            }
            if (view.disks.isNotEmpty()) {
                title("Disks")
                itemsIndexed(view.disks, key = { _, d -> "d/${d.mount}" }, contentType = { _, _ -> "disk" }) { i, d ->
                    DiskRow(d, RowPlace.of(i, view.disks.size), hubItem().dimmed(old))
                }
            }
            if (view.rx != null || view.tx != null) {
                title("Network")
                item("network", "network") {
                    val rx = history["rx"].orEmpty()
                    val tx = history["tx"].orEmpty()
                    // One scale for both, so the taller line is the busier way.
                    val top = maxOf((rx + tx).maxOfOrNull { it.v } ?: 0f, 64f * 1024)
                    Column(hubItem().dimmed(old)) {
                        RateRow("Download", Glyphs.Down, view.rx ?: 0, rx, top, RowPlace.First)
                        RateRow("Upload", Glyphs.Up, view.tx ?: 0, tx, top, RowPlace.Last)
                    }
                }
            }
            units("Services", "s", view.services, old)
            units("Containers", "c", view.containers, old)
            val procs = if (byMemory) view.topMemory else view.topCpu
            if (view.topCpu.isNotEmpty() || view.topMemory.isNotEmpty()) {
                item("t/Busiest", "title") {
                    HubSection("Busiest", hubItem(SectionGap), action = if (byMemory) "By memory" else "By CPU") { byMemory = !byMemory }
                }
                itemsIndexed(procs, key = { i, _ -> "p/$i" }, contentType = { _, _ -> "proc" }) { i, p ->
                    SlimRow(RowPlace.of(i, procs.size), hubItem().dimmed(old)) {
                        Name(p.name)
                        Value(if (byMemory) p.memory else p.cpu)
                    }
                }
            }
            if (view.about.isNotEmpty()) {
                title("About")
                itemsIndexed(view.about, key = { _, a -> "a/${a.first}" }, contentType = { _, _ -> "about" }) { i, (label, value) ->
                    SlimRow(RowPlace.of(i, view.about.size), hubItem()) {
                        Text(label, Modifier.width(112.dp), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Text(value, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurface,
                            textAlign = TextAlign.End, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
        }
    }
}

private val SectionGap = Modifier.padding(top = HubSpace.l)

private fun LazyListScope.title(text: String, count: Int? = null) = item("t/$text", "title") { HubSection(text, hubItem(SectionGap), count) }

private fun LazyListScope.units(title: String, prefix: String, units: List<UnitView>, old: Boolean) {
    if (units.isEmpty()) return
    title(title, units.size)
    itemsIndexed(units, key = { _, u -> "$prefix/${u.key}" }, contentType = { _, _ -> "unit" }) { i, u -> UnitRow(u, RowPlace.of(i, units.size), old) }
}

@Composable
private fun LazyItemScope.UnitRow(u: UnitView, place: RowPlace, old: Boolean) {
    SlimRow(place, hubItem().dimmed(old), inset = true) {
        HubDot(if (old) HubTone.Neutral else u.tone, size = 7.dp)
        Spacer(Modifier.width(11.dp))
        Name(u.name, muted = u.tone == HubTone.Neutral)
        Value(u.detail, if (u.tone == HubTone.Bad || u.tone == HubTone.Warn) u.tone else HubTone.Neutral)
    }
}

@Composable
private fun MeterRow(m: MeterView, samples: List<Sample>, place: RowPlace, modifier: Modifier) {
    SlimRow(place, modifier) {
        Column(Modifier.weight(1f).padding(vertical = 3.dp)) {
            Text(m.label, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurface, maxLines = 1)
            m.detail?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1,
                overflow = TextOverflow.Ellipsis) }
        }
        Sparkline(samples, Modifier.padding(horizontal = HubSpace.m).width(88.dp).height(30.dp), m.tone)
        Figure(m.value, m.unit, HubType.figure.copy(textAlign = TextAlign.End), Modifier.width(66.dp), m.ink())
    }
}

@Composable
private fun RateRow(label: String, icon: Glyphs, bps: Long, samples: List<Sample>, top: Float, place: RowPlace) {
    SlimRow(place) {
        Glyph(icon, MaterialTheme.colorScheme.onSurfaceVariant, 17.dp)
        Text(label, Modifier.weight(1f).padding(start = 10.dp), style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurface, maxLines = 1)
        Sparkline(samples, Modifier.padding(horizontal = HubSpace.m).width(88.dp).height(26.dp), top = top)
        Text(formatRate(bps), Modifier.width(66.dp), style = HubType.meta, color = MaterialTheme.colorScheme.onSurface, textAlign = TextAlign.End, maxLines = 1)
    }
}

@Composable
private fun DiskRow(d: DiskView, place: RowPlace, modifier: Modifier) {
    SlimRow(place, modifier) {
        Column(Modifier.padding(vertical = 4.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(d.mount, Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurface, maxLines = 1,
                    overflow = TextOverflow.Ellipsis)
                Text(d.detail, Modifier.padding(start = HubSpace.m), style = HubType.meta, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
            }
            HubMeter(d.share, Modifier.padding(top = 8.dp), fullTone(d.share), 5.dp)
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Temps(temps: List<Pair<String, MeterView>>, modifier: Modifier) {
    HubCard(modifier) {
        FlowRow(horizontalArrangement = Arrangement.spacedBy(20.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            temps.forEach { (label, m) ->
                Row {
                    Text(label, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text(" ${m.value}°", style = MaterialTheme.typography.bodyMedium.copy(fontFeatureSettings = "tnum"), color = m.ink())
                }
            }
        }
    }
}

@Composable
private fun androidx.compose.foundation.layout.RowScope.Name(text: String, muted: Boolean = false) =
    Text(text, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis,
        color = if (muted) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSurface)

@Composable
private fun Value(text: String, tone: HubTone = HubTone.Neutral) =
    Text(text, Modifier.padding(start = HubSpace.m), style = HubType.meta, color = tone.color, maxLines = 1)
