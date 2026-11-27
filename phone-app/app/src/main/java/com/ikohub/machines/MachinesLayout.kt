package com.ikohub.machines

import java.util.Locale
import kotlin.math.roundToInt

// What a machine card shows, as plain data so the grouping and wording are unit-testable.
// MachinesScreen only draws these.

internal enum class Tone { Normal, Ok, Warn, Bad, Idle }

/** One of the 2-3 numbers on the collapsed card. */
internal data class HeadStat(val label: String, val value: String, val fraction: Double)

internal sealed interface DetailRow

/** `label   value`, label column aligned across the section. */
internal data class InfoRow(val label: String, val value: String, val tone: Tone = Tone.Normal) : DetailRow

/** `label   used / total   pct` with a bar under the value. */
internal data class MeterRow(val label: String, val value: String, val fraction: Double) : DetailRow {
    val percent get() = wholePct(fraction)
}

internal data class Chip(val text: String, val tone: Tone)

/** `label   [chip] [chip]`, e.g. temperatures. */
internal data class ChipsRow(val label: String, val chips: List<Chip>) : DetailRow

/** `● title            detail` for services and containers. */
internal data class StatusItem(val title: String, val detail: String, val tone: Tone) : DetailRow

/** `name                 value`, name takes the free width (process lists). */
internal data class ListRow(val title: String, val detail: String) : DetailRow

/** Small caption that splits a section, e.g. "By CPU". */
internal data class SubHeading(val text: String) : DetailRow

/**
 * A titled group. [rows] always show; [folded] sit behind a "[foldLabel]" toggle
 * (healthy services, process lists) so the open card stays short.
 */
internal data class DetailSection(
    val title: String,
    val rows: List<DetailRow>,
    val summary: String? = null,
    val summaryTone: Tone = Tone.Normal,
    val folded: List<DetailRow> = emptyList(),
    val foldLabel: String? = null,
)

// --- formatting ----------------------------------------------------------------

internal fun wholePct(fraction: Double) = "${(fraction.coerceIn(0.0, 1.0) * 100).roundToInt()}%"

internal fun formatTemp(c: Double) = "${c.roundToInt()} °C"

/** "7.5 / 15.4 GB": one unit when both sides share it, else each its own. */
internal fun formatUsed(used: Long, total: Long): String {
    val u = formatBytes(used)
    val t = formatBytes(total)
    val uUnit = u.substringAfter(' ')
    return if (uUnit == t.substringAfter(' ')) "${u.substringBefore(' ')} / $t" else "$u / $t"
}

internal fun levelTone(fraction: Double) = when {
    fraction >= 0.9 -> Tone.Bad
    fraction >= 0.75 -> Tone.Warn
    else -> Tone.Normal
}

internal fun tempTone(c: Double) = when {
    c >= 85 -> Tone.Bad
    c >= 70 -> Tone.Warn
    else -> Tone.Normal
}

// --- collapsed card --------------------------------------------------------------

/** CPU, RAM and main disk, whichever are known. */
internal fun headStats(stats: Stats): List<HeadStat> = listOfNotNull(
    stats.cpuPct?.let { HeadStat("CPU", wholePct(it / 100), it / 100) },
    stats.memory?.let { HeadStat("RAM", wholePct(it.fraction), it.fraction) },
    stats.mainDisk?.let { HeadStat("Disk", wholePct(it.fraction), it.fraction) },
)

/** Right side of the card header. */
internal fun headerStatus(machine: Machine): String = when {
    !machine.online -> "offline"
    machine.stale -> "last known"
    machine.stats?.uptimeS != null -> "up ${formatUptime(machine.stats.uptimeS)}"
    else -> "online"
}

/**
 * The one line under the stats on a closed card, only when something needs a look.
 * Stopped services are not listed here: idle oneshots and pc's remote view are
 * stopped by design, so only failures count.
 */
internal fun issueLine(machine: Machine): Pair<String, Tone>? {
    if (!machine.online) return (machine.error?.let { "Not reachable: $it" } ?: "Not reachable") to Tone.Bad
    val failed = machine.services.filter(Service::failed).map { it.name }
    if (failed.isNotEmpty()) return (failed.joinToString(", ") + " failed") to Tone.Bad
    if (machine.stale) return (machine.error?.let { "Refresh failed: $it" } ?: "Refresh failed") to Tone.Warn
    if (machine.stats == null && machine.limited) return "Online. Update pc-agent to see CPU, memory and disks." to Tone.Idle
    return null
}

// --- open card -------------------------------------------------------------------

/** Above this many services or containers, the healthy ones fold away. */
internal const val FoldOver = 4

internal fun detailSections(machine: Machine, now: Long): List<DetailSection> {
    val stats = machine.stats
    return listOfNotNull(
        statusSection(machine, stats),
        stats?.let(::hardwareSection),
        stats?.let(::storageSection),
        stats?.network?.let(::networkSection),
        servicesSection(machine.services, now),
        containersSection(machine.containers),
        stats?.let(::processSection),
    )
}

private fun statusSection(machine: Machine, stats: Stats?): DetailSection? {
    val rows = buildList {
        machine.error?.takeIf { machine.online }?.let { add(InfoRow("Note", it, Tone.Warn)) }
        // Uptime is on the card header unless the numbers are stale.
        stats?.uptimeS?.takeIf { machine.stale }?.let { add(InfoRow("Uptime", formatUptime(it))) }
        stats?.load?.takeIf { it.isNotEmpty() }?.let {
            add(InfoRow("Load", it.joinToString(" / ") { v -> String.format(Locale.US, "%.2f", v) }))
        }
        stats?.os?.let { add(InfoRow("OS", it)) }
        stats?.kernel?.let { add(InfoRow("Kernel", it)) }
    }
    return rows.takeIf { it.isNotEmpty() }?.let { DetailSection("Status", it) }
}

private fun hardwareSection(stats: Stats): DetailSection? {
    val rows = buildList {
        stats.cpuPct?.let {
            add(MeterRow("CPU", stats.cores?.let { c -> "$c cores" } ?: "", it / 100))
        } ?: stats.cores?.let { add(InfoRow("CPU", "$it cores")) }
        stats.memory?.let { add(MeterRow("Memory", formatUsed(it.used, it.total), it.fraction)) }
        stats.swap?.let { add(MeterRow(stats.swapLabel, formatUsed(it.used, it.total), it.fraction)) }
        stats.gpu?.let { gpu ->
            add(InfoRow("GPU", gpu.name))
            gpu.utilPct?.let { add(MeterRow("GPU load", "", it.coerceIn(0.0, 100.0) / 100)) }
            if (gpu.memUsed != null && gpu.memTotal != null && gpu.memTotal > 0) {
                val vram = Usage(gpu.memTotal, gpu.memUsed.coerceIn(0, gpu.memTotal))
                add(MeterRow("VRAM", formatUsed(vram.used, vram.total), vram.fraction))
            }
        }
        // GPU temp is usually also in temps; list each label once.
        val temps = stats.temps.distinctBy { it.label }.toMutableList()
        stats.gpu?.tempC?.let { t -> if (temps.none { it.label.equals("GPU", true) }) temps += Temp("GPU", t) }
        if (temps.isNotEmpty()) {
            add(ChipsRow("Temps", temps.sortedByDescending { it.c }.map { Chip("${it.label} ${formatTemp(it.c)}", tempTone(it.c)) }))
        }
    }
    return rows.takeIf { it.isNotEmpty() }?.let { DetailSection("Hardware", it) }
}

private fun storageSection(stats: Stats): DetailSection? {
    if (stats.disks.isEmpty()) return null
    val main = stats.mainDisk
    val disks = listOfNotNull(main) + stats.disks.filter { it !== main }.sortedBy { it.mount.lowercase() }
    val summary = stats.disks.sumOf { it.free }.takeIf { it > 0 }?.let { "${formatBytes(it)} free" }
    return DetailSection("Storage", disks.map { MeterRow(it.mount, formatUsed(it.used, it.total), it.fraction) }, summary)
}

private fun networkSection(net: Network): DetailSection? {
    val rows = listOfNotNull(
        net.tailnetIp?.let { InfoRow("Tailnet", it) },
        net.lanIp?.let { InfoRow("LAN", it) },
        net.rxBps?.let { InfoRow("Download", formatRate(it)) },
        net.txBps?.let { InfoRow("Upload", formatRate(it)) },
    )
    return rows.takeIf { it.isNotEmpty() }?.let { DetailSection("Network", it) }
}

private fun serviceTone(s: Service) = when {
    s.failed -> Tone.Bad
    s.active -> Tone.Ok
    else -> Tone.Idle
}

internal fun servicesSection(services: List<Service>, now: Long): DetailSection? {
    if (services.isEmpty()) return null
    // The green dot already says "running"; its detail is how long.
    fun item(s: Service): StatusItem {
        val age = s.since?.takeIf { it in 1..now }?.let { formatUptime(now - it) }
        val detail = if (s.active && s.sub == "running" && age != null) "up $age"
            else listOfNotNull(s.stateText, age?.let { "for $it" }).joinToString(", ")
        return StatusItem(s.name, detail, serviceTone(s))
    }
    // Failed, then stopped, then running; alphabetical inside each.
    val sorted = services.sortedWith(compareBy<Service>({ if (it.failed) 0 else if (!it.active) 1 else 2 }, { it.name.lowercase() }))
    val up = services.count(Service::active)
    val failed = services.count(Service::failed)
    val summary = "$up/${services.size} up"
    val tone = if (failed > 0) Tone.Bad else Tone.Normal
    if (services.size <= FoldOver) return DetailSection("Services", sorted.map(::item), summary, tone)
    val (running, rest) = sorted.partition(Service::active)
    return DetailSection("Services", rest.map(::item), summary, tone,
        folded = running.map(::item), foldLabel = "${running.size} running")
}

internal fun containersSection(containers: List<Container>): DetailSection? {
    if (containers.isEmpty()) return null
    fun item(c: Container) = StatusItem(c.name, c.status.ifBlank { c.state }, if (c.running) Tone.Ok else Tone.Idle)
    val sorted = containers.sortedWith(compareBy<Container>({ it.running }, { it.name.lowercase() }))
    val summary = "${containers.count(Container::running)}/${containers.size} running"
    if (containers.size <= FoldOver) return DetailSection("Containers", sorted.map(::item), summary)
    val (running, rest) = sorted.partition(Container::running)
    return DetailSection("Containers", rest.map(::item), summary, folded = running.map(::item), foldLabel = "${running.size} running")
}

private fun procRow(p: Proc, cpuFirst: Boolean): ListRow {
    val name = if (p.count > 1) "${p.name} ×${p.count}" else p.name
    val cpu = formatPct(p.cpuPct)
    val mem = formatBytes(p.rss)
    return ListRow(name, if (cpuFirst) "$cpu   $mem" else "$mem   $cpu")
}

/** Process lists are detail most people skip: folded by default. */
private fun processSection(stats: Stats): DetailSection? {
    val rows = buildList {
        if (stats.topCpu.isNotEmpty()) {
            add(SubHeading("By CPU"))
            stats.topCpu.forEach { add(procRow(it, cpuFirst = true)) }
        }
        if (stats.topMem.isNotEmpty()) {
            add(SubHeading("By memory"))
            stats.topMem.forEach { add(procRow(it, cpuFirst = false)) }
        }
    }
    return rows.takeIf { it.isNotEmpty() }?.let { DetailSection("Top processes", emptyList(), folded = it, foldLabel = "processes") }
}
