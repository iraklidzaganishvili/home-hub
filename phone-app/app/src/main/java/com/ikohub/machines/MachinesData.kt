package com.ikohub.machines

import java.util.Locale
import org.json.JSONArray
import org.json.JSONObject

// Machines tab data: hub-api GET /api/machines (laptop + pi) and pc-agent GET /api/sysinfo (pc).
// Every field is optional so an older server still renders what it has.

internal data class Usage(val total: Long, val used: Long) {
    val fraction get() = if (total > 0) (used.toDouble() / total).coerceIn(0.0, 1.0) else 0.0
    val percent get() = (fraction * 100).toInt()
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
    val maxTemp get() = temps.maxByOrNull { it.c }
}

internal data class Service(val id: String, val name: String, val description: String, val active: Boolean,
    val state: String, val sub: String, val since: Long?) {
    val failed get() = state == "failed"
    val stateText get() = if (active) sub.ifBlank { "active" } else state
}

internal data class Container(val name: String, val state: String, val status: String) {
    val running get() = state == "running"
}

internal data class Machine(
    val id: String,
    val name: String,
    val role: String,
    val online: Boolean,
    val error: String? = null,
    val stats: Stats? = null,
    val services: List<Service> = emptyList(),
    val containers: List<Container> = emptyList(),
    /** Only reachability is known (old pc-agent without /api/sysinfo). */
    val limited: Boolean = false,
    /** The last refresh failed; these numbers are from before. */
    val stale: Boolean = false,
)

private fun JSONObject.str(field: String): String? = when (val value = opt(field)) {
    is String -> value.takeIf(String::isNotBlank)
    else -> null
}

private fun JSONObject.long(field: String): Long? = when (val value = opt(field)) {
    is Number -> value.toLong()
    is String -> value.toLongOrNull()
    else -> null
}

private fun JSONObject.double(field: String): Double? = when (val value = opt(field)) {
    is Number -> value.toDouble().takeIf { it.isFinite() }
    else -> null
}

private fun JSONArray?.objects(): List<JSONObject> = if (this == null) emptyList() else (0 until length()).mapNotNull(::optJSONObject)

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
        error = json.str("error"),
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

/** The console target for [machine]'s Terminal button, or null when it has none. */
internal fun consoleTarget(machine: Machine): String? =
    machine.id.takeIf { it in ConsoleMachineIds && com.ikohub.term.consoleAllowed(it) }

/** pc when only `/api/health` answered (pc-agent not yet updated). */
internal fun pcFromHealth(raw: String): Machine {
    val host = runCatching { JSONObject(raw).str("host") }.getOrNull()
    return Machine("pc", "pc", listOfNotNull(PcRole, host).joinToString(" · "), online = true, limited = true)
}

internal fun offline(id: String, error: String?, role: String = if (id == "pc") PcRole else "") =
    Machine(id, id, role, online = false, error = error)

/**
 * Next list after a refresh. A failed source keeps its last numbers marked stale
 * (one bad poll shouldn't blank the screen); without history it shows offline rows.
 */
internal fun merge(previous: List<Machine>, servers: Result<List<Machine>>, pc: Machine): List<Machine> {
    val old = previous.associateBy(Machine::id)
    val serverRows = servers.fold(
        onSuccess = { rows -> ServerIds.map { id -> rows.firstOrNull { it.id == id } ?: offline(id, "not reported") } +
            rows.filter { it.id !in ServerIds && it.id != "pc" } },
        onFailure = { error ->
            ServerIds.map { id ->
                old[id]?.takeIf { it.online }?.copy(stale = true, error = error.message)
                    ?: offline(id, error.message ?: "hub-api unreachable")
            }
        },
    )
    return serverRows + pc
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

internal fun formatUptime(seconds: Long): String {
    val days = seconds / 86_400
    val hours = seconds % 86_400 / 3600
    val minutes = seconds % 3600 / 60
    return when {
        days > 0 -> "${days}d ${hours}h"
        hours > 0 -> "${hours}h ${minutes}m"
        else -> "${minutes}m"
    }
}

internal fun formatPct(value: Double) =
    if (value < 10) String.format(Locale.US, "%.1f%%", value) else "${value.toInt()}%"

internal fun formatLoad(load: List<Double>) = load.joinToString(" ") { String.format(Locale.US, "%.2f", it) }
