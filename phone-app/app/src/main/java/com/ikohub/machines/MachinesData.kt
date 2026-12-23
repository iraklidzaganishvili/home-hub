package com.ikohub.machines

import androidx.compose.runtime.Immutable
import java.util.Locale
import org.json.JSONArray
import org.json.JSONObject

// Machines tab data: hub-api GET /api/machines (laptop + pi) and pc-agent GET /api/sysinfo (pc).
// Every field is optional so an older server still renders what it has.

@Immutable internal data class Usage(val total: Long, val used: Long) {
    val fraction get() = if (total > 0) (used.toDouble() / total).coerceIn(0.0, 1.0) else 0.0
}

internal data class Disk(val mount: String, val total: Long, val used: Long, val free: Long) {
    val fraction get() = if (total > 0) (used.toDouble() / total).coerceIn(0.0, 1.0) else 0.0
}

internal data class Temp(val label: String, val c: Double)
internal data class Proc(val pid: Long, val name: String, val user: String, val rss: Long, val cpuPct: Double, val count: Int)
internal data class Gpu(val name: String, val tempC: Double?, val utilPct: Double?, val memUsed: Long?, val memTotal: Long?)
internal data class Network(val tailnetIp: String?, val lanIp: String?, val rxBps: Long?, val txBps: Long?)

internal data class Stats(
    val uptimeS: Long?,
    val load: List<Double>,
    val cores: Int?,
    val cpuPct: Double?,
    val memory: Usage?,
    val swap: Usage?,
    val swapLabel: String,
    val disks: List<Disk>,
    val temps: List<Temp>,
    val gpu: Gpu?,
    val network: Network?,
    val os: String?,
    val kernel: String?,
    val topCpu: List<Proc>,
    val topMem: List<Proc>,
) {
    /** `/` or `C:` first, else the biggest. */
    val mainDisk get() = disks.firstOrNull { it.mount == "/" || it.mount.equals("C:", true) } ?: disks.maxByOrNull { it.total }
    val hottest get() = temps.maxByOrNull { it.c }
    val fullest get() = disks.maxByOrNull { it.fraction }
}

internal data class Service(val id: String, val name: String, val description: String, val active: Boolean,
    val state: String, val sub: String, val since: Long?) {
    val failed get() = state == "failed"
    /** systemd starts it again and again. */
    val looping get() = state == "activating" && sub == "auto-restart"
}

internal data class Container(val name: String, val state: String, val status: String) {
    val running get() = state == "running"
    val unhealthy get() = running && "unhealthy" in status
    /** Stopped within the last day or two (docker's own wording): news. One that ended months ago is not. */
    val justStopped get() = !running && state != "created" && RecentStop.containsMatchIn(status)

    private companion object {
        val RecentStop = Regex("""(second|minute|hour)s? ago""")
    }
}

/** Why a machine's numbers are not fresh. */
internal enum class Trouble {
    /** No answer: off, asleep, or the network is down. */
    Silent,
    /** It answered but refused the app's token. */
    Refused,
    /** It answered with an error or something unreadable. */
    Broken,
}

internal data class Machine(
    val id: String,
    val name: String,
    val role: String,
    val online: Boolean,
    val stats: Stats? = null,
    val services: List<Service> = emptyList(),
    val containers: List<Container> = emptyList(),
    /** Only reachability is known (an agent without /api/sysinfo). */
    val limited: Boolean = false,
    val trouble: Trouble? = null,
    /** Epoch seconds of the last answer; the numbers are from then. Null = it never answered. */
    val seenAt: Long? = null,
) {
    /** It stopped answering; [stats] and [services] are what it said last. */
    val stale get() = !online && seenAt != null
}

internal fun JSONObject.str(field: String): String? = when (val value = opt(field)) {
    is String -> value.takeIf(String::isNotBlank)
    else -> null
}

internal fun JSONObject.long(field: String): Long? = when (val value = opt(field)) {
    is Number -> value.toLong()
    is String -> value.toLongOrNull()
    else -> null
}

private fun JSONObject.double(field: String): Double? = when (val value = opt(field)) {
    is Number -> value.toDouble().takeIf { it.isFinite() }
    else -> null
}

internal fun JSONArray?.objects(): List<JSONObject> = if (this == null) emptyList() else (0 until length()).mapNotNull(::optJSONObject)

private fun usage(json: JSONObject?): Usage? {
    json ?: return null
    val total = json.long("total") ?: return null
    if (total <= 0) return null
    return Usage(total, (json.long("used") ?: 0).coerceIn(0, total))
}

private fun procs(array: JSONArray?) = array.objects().mapNotNull {
    val name = it.str("name") ?: return@mapNotNull null
    Proc(it.long("pid") ?: 0, name, it.str("user").orEmpty(), (it.long("rss") ?: 0).coerceAtLeast(0),
        (it.double("cpuPct") ?: 0.0).coerceAtLeast(0.0), (it.long("count") ?: 1).toInt().coerceAtLeast(1))
}

private fun stats(json: JSONObject?): Stats? {
    json ?: return null
    val load = json.optJSONArray("load")?.let { array -> (0 until array.length()).mapNotNull { array.optDouble(it).takeIf(Double::isFinite) } }.orEmpty()
    val gpu = json.optJSONObject("gpu")?.let { g ->
        g.str("name")?.let { Gpu(it, g.double("tempC"), g.double("utilPct"), g.long("memUsed"), g.long("memTotal")) }
    }
    val network = json.optJSONObject("network")?.let {
        Network(it.str("tailnetIp"), it.str("lanIp"), it.long("rxBps"), it.long("txBps"))
    }
    return Stats(
        uptimeS = json.long("uptimeS"),
        load = load,
        cores = json.long("cores")?.toInt(),
        cpuPct = json.double("cpuPct")?.coerceIn(0.0, 100.0),
        memory = usage(json.optJSONObject("memory")),
        swap = usage(json.optJSONObject("swap")),
        swapLabel = json.str("swapLabel") ?: "Swap",
        disks = json.optJSONArray("disks").objects().mapNotNull {
            val mount = it.str("mount") ?: return@mapNotNull null
            val total = it.long("total")?.takeIf { t -> t > 0 } ?: return@mapNotNull null
            Disk(mount, total, (it.long("used") ?: 0).coerceIn(0, total), (it.long("free") ?: 0).coerceAtLeast(0))
        },
        temps = json.optJSONArray("temps").objects().mapNotNull { t ->
            t.str("label")?.let { label -> t.double("c")?.let { Temp(label, it) } }
        },
        gpu = gpu,
        network = network,
        os = json.str("os"),
        kernel = json.str("kernel"),
        topCpu = procs(json.optJSONArray("topCpu")),
        topMem = procs(json.optJSONArray("topMem")),
    )
}

internal fun parseMachine(json: JSONObject): Machine? {
    val id = json.str("id") ?: return null
    return Machine(
        id = id,
        name = json.str("name") ?: id,
        role = json.str("role").orEmpty(),
        online = json.optBoolean("online", false),
        stats = stats(json.optJSONObject("stats")),
        services = json.optJSONArray("services").objects().mapNotNull {
            val sid = it.str("id") ?: return@mapNotNull null
            val state = it.str("state") ?: "unknown"
            Service(sid, it.str("name") ?: sid, it.str("description").orEmpty(), it.optBoolean("active", state == "active"),
                state, it.str("sub").orEmpty(), it.long("since"))
        },
        containers = json.optJSONArray("containers").objects().mapNotNull {
            val name = it.str("name") ?: return@mapNotNull null
            Container(name, it.str("state") ?: "unknown", it.str("status").orEmpty())
        },
    )
}

/** `{"machines":[...]}` from hub-api. */
internal fun parseMachines(raw: String): List<Machine> =
    JSONObject(raw).optJSONArray("machines").objects().mapNotNull(::parseMachine)

/** pc from pc-agent's `/api/sysinfo`. */
internal fun parsePc(raw: String): Machine =
    (parseMachine(JSONObject(raw)) ?: Machine("pc", "pc", PcRole, online = true)).copy(id = "pc")

internal const val PcRole = "Your PC"
internal val ServerIds = listOf("laptop", "pi")

/**
 * Machines with an SSH/shell console on pc's pc-agent (laptop → laptop@, pi → pi@pi, pc → local pwsh).
 * Anything else (guest-arch above all) gets no Terminal button.
 */
internal val ConsoleMachineIds = setOf("laptop", "pi", "pc")

/**
 * The console target for [machine]'s Terminal button, or null when it has none. Every console, laptop's and pi's
 * too, runs on the PC's agent (`term`), so none is offered while the booted side doesn't serve it.
 */
internal fun consoleTarget(machine: Machine, side: com.ikohub.PcSide? = com.ikohub.PcHost.side.value): String? =
    machine.id.takeIf { it in ConsoleMachineIds && com.ikohub.term.consoleAllowed(it) && side?.has("term") != false }

/** pc when only `/api/health` answered: its agent has no `/api/sysinfo`. */
internal val pcWithoutStats = Machine("pc", "pc", PcRole, online = true, limited = true)

internal fun offline(id: String, trouble: Trouble = Trouble.Silent) =
    Machine(id, id, if (id == "pc") PcRole else "", online = false, trouble = trouble)

/** A machine keeps its last answer this long before it counts as gone: one missed poll must not blink the screen. */
internal const val GraceS = 14L

/** [old] after a poll that brought [fresh]. A machine that stops answering keeps its last numbers, marked stale. */
internal fun settle(old: Machine?, fresh: Machine, now: Long): Machine = when {
    fresh.online -> fresh.copy(seenAt = now)
    old?.seenAt == null -> fresh
    old.online && now - old.seenAt < GraceS -> old
    else -> old.copy(online = false, trouble = fresh.trouble ?: Trouble.Silent)
}

// --- formatting ----------------------------------------------------------------

internal fun formatBytes(bytes: Long): String {
    val units = listOf("B", "KB", "MB", "GB", "TB")
    var value = bytes.toDouble().coerceAtLeast(0.0)
    var unit = 0
    while (value >= 1024 && unit < units.lastIndex) {
        value /= 1024
        unit++
    }
    return when {
        unit == 0 -> "${value.toLong()} B"
        value >= 100 -> String.format(Locale.US, "%.0f %s", value, units[unit])
        else -> String.format(Locale.US, "%.1f %s", value, units[unit])
    }
}

internal fun formatRate(bps: Long) = formatBytes(bps) + "/s"

/** "12 min", "5 h", "73 days": one unit, enough for "up ..." and "... ago". */
internal fun formatSpan(seconds: Long): String = when {
    seconds < 3600 -> "${(seconds / 60).coerceAtLeast(1)} min"
    seconds < 48 * 3600 -> "${seconds / 3600} h"
    else -> "${seconds / 86_400} days"
}

internal fun formatAgo(seconds: Long): String = if (seconds < 60) "just now" else formatSpan(seconds) + " ago"

/** "7.5 of 15.4 GB": one unit when both sides share it, else each its own. */
internal fun formatUsed(used: Long, total: Long): String {
    val u = formatBytes(used)
    val t = formatBytes(total)
    return if (u.substringAfter(' ') == t.substringAfter(' ')) "${u.substringBefore(' ')} of $t" else "$u of $t"
}
