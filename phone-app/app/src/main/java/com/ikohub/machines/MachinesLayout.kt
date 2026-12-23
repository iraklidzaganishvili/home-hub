package com.ikohub.machines

import androidx.compose.runtime.Immutable
import com.ikohub.PcSide
import com.ikohub.ui.kit.Glyphs
import com.ikohub.ui.kit.HubTone
import com.ikohub.ui.kit.loadTone
import java.util.Locale
import kotlin.math.roundToInt

// What the Machines tab shows, as plain data built when an answer arrives; the screens only draw it.

/** One number with its bar: [share] fills it (0..1), [value] and [unit] are what is written. */
@Immutable internal data class MeterView(val key: String, val label: String, val share: Float, val value: Int, val unit: String = "%",
    val detail: String? = null, val tone: HubTone = HubTone.Neutral)

/** Something that needs a look, one line; [aside] is the small fact after it (since when, what is left). [machine] is the id its tap opens. */
@Immutable internal data class Problem(val key: String, val machine: String, val where: String, val text: String, val aside: String? = null,
    val tone: HubTone = HubTone.Bad)

/** [Unknown]: nothing at all answers, so the phone is offline and nobody can say how the PC is. */
internal enum class PcMode { Checking, On, Off, Unknown }

@Immutable internal data class PcView(val mode: PcMode, val line: String, val meters: List<MeterView> = emptyList(), val note: String? = null,
    val canControl: Boolean = false, val canTerm: Boolean = false, val canPower: Boolean = false, val broken: List<Problem> = emptyList())

@Immutable internal data class ServerView(val id: String, val name: String, val icon: Glyphs, val line: String, val tone: HubTone, val online: Boolean,
    val meters: List<MeterView>, val running: String?, val broken: List<Problem>, val terminal: String?)

@Immutable internal data class MachinesUi(val headline: String, val tone: HubTone, val live: Boolean, val offline: Boolean,
    val problems: List<Problem>, val pc: PcView, val servers: List<ServerView>?)

@Immutable internal data class DiskView(val mount: String, val detail: String, val share: Float)
/** A service or container: [detail] is how long it has been in its state. */
@Immutable internal data class UnitView(val key: String, val name: String, val detail: String, val tone: HubTone)
@Immutable internal data class ProcView(val name: String, val cpu: String, val memory: String)

@Immutable internal data class DetailView(val id: String, val name: String, val line: String, val online: Boolean, val problems: List<Problem>,
    val meters: List<MeterView>, val temps: List<Pair<String, MeterView>>, val disks: List<DiskView>, val rx: Long?, val tx: Long?,
    val services: List<UnitView>, val containers: List<UnitView>, val topCpu: List<ProcView>, val topMemory: List<ProcView>,
    val about: List<Pair<String, String>>, val terminal: String?, val tone: HubTone)

// ---------------------------------------------------------------- numbers

private fun percent(share: Double) = (share.coerceIn(0.0, 1.0) * 100).roundToInt()

/** A busy CPU is normal work: it only turns yellow, and only near the top. Swap in use is normal too. */
private fun busyTone(share: Double) = if (share >= 0.9) HubTone.Warn else HubTone.Neutral

/** The kit's load colours, but quiet while there is room: nine peach bars would drown the one button. */
internal fun fullTone(share: Float) = loadTone(share).let { if (it == HubTone.Accent) HubTone.Neutral else it }

internal const val HotC = 85.0

private fun tempTone(c: Double) = when {
    c >= HotC -> HubTone.Bad
    c >= 75 -> HubTone.Warn
    else -> HubTone.Neutral
}

/** Everything that changes from second to second, in reading order. The keys name the sparklines' samples. */
internal fun meters(stats: Stats): List<MeterView> = buildList {
    stats.cpuPct?.let { cpu ->
        val load = stats.load.firstOrNull()?.let { String.format(Locale.US, "load %.2f", it) }
        add(MeterView("cpu", "CPU", (cpu / 100).toFloat(), cpu.roundToInt(), detail = listOfNotNull(stats.cores?.let { "$it cores" }, load)
            .joinToString(", ").ifBlank { null }, tone = busyTone(cpu / 100)))
    }
    stats.memory?.let { add(MeterView("memory", "Memory", it.fraction.toFloat(), percent(it.fraction), detail = formatUsed(it.used, it.total),
        tone = fullTone(it.fraction.toFloat()))) }
    stats.gpu?.utilPct?.let { add(MeterView("gpu", "GPU", (it / 100).toFloat().coerceIn(0f, 1f), it.roundToInt().coerceIn(0, 100),
        detail = stats.gpu.name)) }
    stats.gpu?.let { gpu ->
        val total = gpu.memTotal?.takeIf { it > 0 } ?: return@let
        val used = gpu.memUsed?.coerceIn(0, total) ?: return@let
        val share = used.toDouble() / total
        add(MeterView("vram", "GPU memory", share.toFloat(), percent(share), detail = formatUsed(used, total), tone = busyTone(share)))
    }
    stats.swap?.let { add(MeterView("swap", stats.swapLabel, it.fraction.toFloat(), percent(it.fraction), detail = formatUsed(it.used, it.total),
        tone = busyTone(it.fraction))) }
    sensors(stats).firstOrNull()?.let { add(MeterView("temp", "Temperature", (it.c / 100).toFloat().coerceIn(0f, 1f), it.c.roundToInt(), "°",
        "${it.label} is the hottest", tempTone(it.c))) }
}

/** Every sensor once, hottest first; the GPU's own reading joins them when no sensor has its name. */
private fun sensors(stats: Stats): List<Temp> {
    val all = stats.temps.distinctBy { it.label }
    val gpu = stats.gpu?.tempC?.takeIf { all.none { t -> t.label.equals("GPU", true) } }?.let { Temp("GPU", it) }
    return (all + listOfNotNull(gpu)).sortedByDescending { it.c }
}

private fun diskMeter(disk: Disk) = MeterView("disk", "Disk", disk.fraction.toFloat(), percent(disk.fraction), tone = fullTone(disk.fraction.toFloat()))

/** The three numbers on a card. Disk is the fullest one, so pi's says how its storage is. */
internal fun cardMeters(stats: Stats, gpu: Boolean): List<MeterView> {
    val all = meters(stats).associateBy(MeterView::key)
    return listOfNotNull(all["cpu"], all["memory"], all["gpu"].takeIf { gpu } ?: stats.fullest?.let(::diskMeter))
}

// ---------------------------------------------------------------- what is wrong

/** A sensor is a problem only when its last samples agree: one spike must not put a line on the screen and take it away. */
private fun sustained(samples: List<Sample>?, over: Float) = samples == null || samples.takeLast(3).all { it.v >= over }

/**
 * Everything on [machine] that needs a look, worst first. The servers' lists are hand-picked services that always run,
 * so there any stopped one counts; the PC's own list has some that rest by design, so there only a failed one does.
 */
internal fun problemsOf(machine: Machine, history: Map<String, List<Sample>>, now: Long): List<Problem> {
    if (!machine.online) return emptyList()
    fun problem(key: String, text: String, aside: String? = null, tone: HubTone = HubTone.Bad) =
        Problem("${machine.id}/$key", machine.id, machine.name, text, aside, tone)
    fun ago(since: Long?) = since?.takeIf { it in 1..now }?.let { formatAgo(now - it) }
    val stats = machine.stats
    return buildList {
        machine.services.forEach { s ->
            when {
                s.failed -> add(problem("s/${s.id}", "${s.name} failed", ago(s.since)))
                s.looping -> add(problem("s/${s.id}", "${s.name} keeps restarting"))
                !s.active && s.state in Stopped && machine.id != "pc" -> add(problem("s/${s.id}", "${s.name} stopped", ago(s.since)))
            }
        }
        machine.containers.forEach { c ->
            when {
                c.state == "restarting" -> add(problem("c/${c.name}", "${c.name} keeps restarting"))
                c.unhealthy -> add(problem("c/${c.name}", "${c.name} is unhealthy", tone = HubTone.Warn))
                c.justStopped -> add(problem("c/${c.name}", "${c.name} stopped", stoppedAgo(c), HubTone.Warn))
            }
        }
        stats?.disks?.filter { it.fraction >= 0.9 }?.forEach {
            val name = if (it.mount == "/") "Disk" else it.mount
            add(problem("d/${it.mount}", "$name is ${percent(it.fraction)}% full", "${formatBytes(it.free)} left"))
        }
        stats?.let(::sensors)?.firstOrNull()?.takeIf { it.c >= HotC && sustained(history["temp"], (HotC / 100).toFloat()) }
            ?.let { add(problem("temp", "${it.label} is hot", "${it.c.roundToInt()} °C")) }
        val memory = stats?.memory?.fraction ?: 0.0
        val swap = stats?.swap?.fraction ?: 0.0
        if (memory >= 0.9 && swap >= 0.8 && sustained(history["memory"], 0.9f)) {
            add(problem("swap", "Memory is full", "${stats?.swapLabel?.lowercase()} at ${percent(swap)}%"))
        }
    }.sortedBy { it.tone != HubTone.Bad }
}

private val Stopped = setOf("inactive", "deactivating", "unknown")

/** "Exited (255) 2 months ago" -> "2 months ago". */
private fun stoppedAgo(c: Container) = c.status.substringAfter(") ").ifBlank { c.state }.replaceFirstChar(Char::lowercase)
    .replace("minutes", "min").replace("seconds", "s").replace(Regex("(\\d+) hours"), "$1 h")

// ---------------------------------------------------------------- the tab

private fun icon(id: String) = when (id) {
    "pc" -> Glyphs.Monitor
    "laptop" -> Glyphs.Laptop
    else -> Glyphs.Server
}

private fun lastSeen(machine: Machine, now: Long) = machine.seenAt?.let { "Last seen ${formatAgo(now - it)}" }

private fun uptime(stats: Stats?) = stats?.uptimeS?.let { "up ${formatSpan(it)}" }

private fun pcOs(side: PcSide?) = side?.os ?: "Windows"

private fun pcView(pc: Machine?, side: PcSide?, history: Map<String, List<Sample>>, now: Long, noNetwork: Boolean, restarting: Boolean = false): PcView {
    pc ?: return PcView(PcMode.Checking, "Checking…")
    val os = pcOs(side)
    val stats = pc.stats
    if (!pc.online) {
        // It went away for its updates and comes back by itself: not asleep, nothing to wake.
        if (restarting) return PcView(PcMode.Unknown, "Restarting", stats?.let { cardMeters(it, gpu = true) }.orEmpty())
        if (noNetwork) return PcView(PcMode.Unknown, lastSeen(pc, now) ?: "Not reachable from here", stats?.let { cardMeters(it, gpu = true) }.orEmpty())
        if (pc.trouble != Trouble.Silent) return PcView(PcMode.Unknown, "Answers, but not to this app")
        return PcView(PcMode.Off, listOfNotNull("Asleep", "last on $os".takeIf { side != null || pc.seenAt != null }).joinToString(", ") +
            pc.seenAt?.let { " " + formatAgo(now - it) }.orEmpty())
    }
    val control = side?.has("screen") != false
    val term = consoleTarget(pc, side) != null
    val note = when {
        stats != null -> null
        control -> "No live numbers from $os yet."
        else -> "No remote control or live numbers on $os yet."
    }
    return PcView(PcMode.On, listOfNotNull("On $os", uptime(stats)).joinToString(", "), stats?.let { cardMeters(it, gpu = true) }.orEmpty(), note,
        control, term, canPower = control || side?.has("to_windows") == true, broken = problemsOf(pc, history, now))
}

private fun serverLine(m: Machine, now: Long, lost: Trouble?): String = when {
    m.online -> listOfNotNull(m.role.ifBlank { null }, uptime(m.stats)).joinToString(", ").ifBlank { "Online" }
    m.seenAt != null -> lastSeen(m, now)!!
    // pi's numbers come through laptop: without it nobody knows how pi is.
    lost != null && m.id != "laptop" -> "Unknown while laptop is silent"
    else -> "Not answering"
}

/** Red only for the machine that is known to be silent, not for one nobody could ask. */
private fun serverTone(m: Machine, lost: Trouble?) = if (m.online) HubTone.Good else if (lost == null) HubTone.Bad else HubTone.Neutral

private fun runningLine(m: Machine): String? {
    val services = m.services.count(Service::active)
    val containers = m.containers.count(Container::running)
    val first = when {
        m.services.isEmpty() -> null
        services < m.services.size -> "$services of ${m.services.size} services"
        else -> if (services == 1) "1 service" else "$services services"
    }
    val second = containers.takeIf { it > 0 }?.let { if (it == 1) "1 container" else "$it containers" }
    return listOfNotNull(first, second).joinToString(", ").ifBlank { null }?.let { "$it running" }
}

/** What [Snapshot] looks like on the tab. [side] is the PC's booted OS and what its agent serves; [restarting]: the PC is, for its updates. */
internal fun machinesUi(s: Snapshot, side: PcSide?, restarting: Boolean = false): MachinesUi {
    val noNetwork = s.serversLost == Trouble.Silent && s.pc?.online == false && s.pc.trouble == Trouble.Silent
    val pc = pcView(s.pc, side, s.history["pc"].orEmpty(), s.now, noNetwork, restarting)
    val broken = s.servers.orEmpty().associate { it.id to problemsOf(it, s.history[it.id].orEmpty(), s.now) }
    val servers = s.servers?.map { m ->
        ServerView(m.id, m.name, icon(m.id), serverLine(m, s.now, s.serversLost), serverTone(m, s.serversLost), m.online, m.stats?.let { cardMeters(it, gpu = false) }.orEmpty(),
            runningLine(m), broken[m.id].orEmpty(), consoleTarget(m, side).takeIf { pc.mode == PcMode.On })
    }
    val problems = if (noNetwork) emptyList() else (machineProblems(s) + broken.values.flatten() + pc.broken).sortedBy { it.tone != HubTone.Bad }
    val seen = (s.servers.orEmpty() + listOfNotNull(s.pc)).mapNotNull(Machine::seenAt).maxOrNull()
    val (headline, tone) = when {
        noNetwork -> (seen?.let { "Last update ${formatAgo(s.now - it)}" } ?: "Not reachable") to HubTone.Warn
        // Nothing yet, or only what was there when the tab was last open.
        s.servers == null || s.pc == null || s.now - s.polledAt > 30 -> "Checking…" to HubTone.Neutral
        problems.size == 1 -> problems[0].let { p -> if (p.where in p.text) p.text else "${p.text} on ${p.where}" } to problems[0].tone
        problems.isNotEmpty() -> "${problems.size} things need a look" to problems[0].tone
        restarting -> "All fine, the PC is restarting" to HubTone.Good
        pc.mode == PcMode.Off -> "All fine, the PC is asleep" to HubTone.Good
        else -> "All fine" to HubTone.Good
    }
    return MachinesUi(headline, tone, live = tone == HubTone.Good, noNetwork, problems, pc, servers)
}

/** The machines themselves: one that doesn't answer at all. A sleeping PC is not a problem. */
private fun machineProblems(s: Snapshot): List<Problem> = buildList {
    fun gone(m: Machine, text: String) = add(Problem("${m.id}/gone", m.id, m.name, text))
    val servers = s.servers.orEmpty()
    when (s.serversLost) {
        null -> servers.filter { !it.online }.forEach { gone(it, "${it.name} isn't answering") }
        Trouble.Silent -> servers.firstOrNull()?.let { gone(it, "${it.name} isn't answering") }
        Trouble.Refused -> servers.firstOrNull()?.let { gone(it, "${it.name} refused the app's token, check Settings") }
        Trouble.Broken -> servers.firstOrNull()?.let { gone(it, "The hub server on ${it.name} has a problem") }
    }
    s.pc?.takeIf { !it.online && it.trouble == Trouble.Refused }?.let { gone(it, "${it.name} refused the app's token, check Settings") }
    s.pc?.takeIf { !it.online && it.trouble == Trouble.Broken }?.let { gone(it, "The agent on ${it.name} has a problem") }
}

// ---------------------------------------------------------------- one machine in full

internal fun detailOf(id: String, s: Snapshot, side: PcSide?, restarting: Boolean = false): DetailView? {
    val m = (s.servers.orEmpty() + listOfNotNull(s.pc)).firstOrNull { it.id == id } ?: return null
    val stats = m.stats
    val line = if (id == "pc") pcView(m, side, emptyMap(), s.now, noNetwork = false, restarting).line else serverLine(m, s.now, s.serversLost)
    val sensors = stats?.let(::sensors).orEmpty()
    return DetailView(
        id = id, name = m.name, line = line, online = m.online,
        problems = problemsOf(m, s.history[id].orEmpty(), s.now),
        meters = stats?.let(::meters).orEmpty(),
        // One sensor is already the temperature meter.
        temps = if (sensors.size < 2) emptyList() else sensors.map {
            it.label to MeterView(it.label, it.label, (it.c / 100).toFloat(), it.c.roundToInt(), "°", tone = tempTone(it.c)) },
        disks = stats?.disks.orEmpty().sortedByDescending { it === stats?.mainDisk }.map {
            DiskView(it.mount, "${formatBytes(it.free)} free of ${formatBytes(it.total)}", it.fraction.toFloat()) },
        rx = stats?.network?.rxBps, tx = stats?.network?.txBps,
        services = m.services.sortedWith(compareBy({ serviceOrder(it) }, { it.name.lowercase() })).map { serviceView(it, s.now) },
        containers = m.containers.sortedWith(compareBy({ containerOrder(it) }, { it.name.lowercase() })).map(::containerView),
        topCpu = stats?.topCpu.orEmpty().map(::procView), topMemory = stats?.topMem.orEmpty().map(::procView),
        about = listOfNotNull(m.role.ifBlank { null }?.let { "Role" to it }, stats?.os?.let { "System" to it }, stats?.kernel?.let { "Kernel" to it },
            stats?.uptimeS?.takeIf { m.online }?.let { "Uptime" to formatSpan(it) }, stats?.network?.tailnetIp?.let { "Tailnet" to it },
            stats?.network?.lanIp?.let { "Home network" to it }),
        terminal = consoleTarget(m, side).takeIf { s.pc?.online == true },
        tone = if (id == "pc" && !m.online) HubTone.Neutral else serverTone(m, s.serversLost),
    )
}

private fun serviceOrder(s: Service) = if (s.failed || s.looping) 0 else if (!s.active) 1 else 2

private fun serviceView(s: Service, now: Long): UnitView {
    val span = s.since?.takeIf { it in 1..now }?.let { formatSpan(now - it) }
    val (word, tone) = when {
        s.failed -> "Failed" to HubTone.Bad
        s.looping -> "Keeps restarting" to HubTone.Bad
        !s.active -> s.state.replaceFirstChar(Char::uppercase).let { if (it == "Inactive") "Stopped" else it } to HubTone.Neutral
        // A timer waits by design.
        s.sub == "waiting" -> "Scheduled" to HubTone.Good
        else -> null to HubTone.Good
    }
    val detail = when {
        word == null -> span ?: "Running"
        s.active || span == null -> word
        else -> "$word $span ago"
    }
    return UnitView(s.id, s.name, detail, tone)
}

/** Trouble, running, then what ended long ago. */
private fun containerOrder(c: Container) = if (c.state == "restarting" || c.unhealthy || c.justStopped) 0 else if (c.running) 1 else 2

private fun containerView(c: Container): UnitView {
    val up = c.status.removePrefix("Up ").substringBefore(" (").ifBlank { "Running" }
    return when {
        c.state == "restarting" -> UnitView(c.name, c.name, "Keeps restarting", HubTone.Bad)
        c.unhealthy -> UnitView(c.name, c.name, "Unhealthy, up $up", HubTone.Warn)
        c.running -> UnitView(c.name, c.name, up, HubTone.Good)
        c.justStopped -> UnitView(c.name, c.name, "Stopped ${stoppedAgo(c)}", HubTone.Warn)
        else -> UnitView(c.name, c.name, "Stopped ${stoppedAgo(c)}", HubTone.Neutral)
    }
}

private fun procView(p: Proc) = ProcView(if (p.count > 1) "${p.name}, ${p.count} processes" else p.name,
    if (p.cpuPct < 10) String.format(Locale.US, "%.1f%%", p.cpuPct) else "${p.cpuPct.roundToInt()}%", formatBytes(p.rss))
