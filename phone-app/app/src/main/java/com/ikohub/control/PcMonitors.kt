package com.ikohub.control

import androidx.compose.runtime.Immutable
import com.ikohub.HubApi
import com.ikohub.bodyOrThrow
import kotlin.math.abs
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject

/** One screen of the PC: [name] is the connector ("DP-3"), [label] what the phone calls it. */
@Immutable
internal data class PcMonitor(val name: String, val label: String)

/** The PC's screens in reading order and the one being shown. */
@Immutable
internal data class PcMonitors(val list: List<PcMonitor>, val current: String?) {
    /** The screen one tap away: the next one, back to the first after the last. */
    val next: PcMonitor? get() = if (list.size < 2) null else list[(list.indexOfFirst { it.name == current } + 1) % list.size]
}

/** `GET/POST /api/control/monitors`: named by where they stand on the desk, not by their connector. */
internal fun parseMonitors(raw: String): PcMonitors {
    val json = JSONObject(raw)
    val array = json.optJSONArray("monitors")
    class Spot(val name: String, val x: Int, val y: Int)
    val spots = (0 until (array?.length() ?: 0)).mapNotNull { array?.optJSONObject(it) }
        .mapNotNull { m -> m.optString("name").takeIf(String::isNotBlank)?.let { Spot(it, m.optInt("x"), m.optInt("y")) } }
    val stacked = spots.size > 1 && spots.maxOf { it.y } - spots.minOf { it.y } > spots.maxOf { it.x } - spots.minOf { it.x }
    val sorted = if (stacked) spots.sortedBy { it.y } else spots.sortedWith(compareBy({ it.x }, { it.y }))
    val labels = when (sorted.size) {
        2 -> if (stacked) listOf("Top", "Bottom") else listOf("Left", "Right")
        3 -> if (stacked) listOf("Top", "Middle", "Bottom") else listOf("Left", "Middle", "Right")
        else -> List(sorted.size) { "Screen ${it + 1}" }
    }
    return PcMonitors(sorted.mapIndexed { i, m -> PcMonitor(m.name, labels[i]) },
        json.optString("current").takeIf { !json.isNull("current") && it.isNotBlank() })
}

internal suspend fun HubApi.pcMonitors(): PcMonitors =
    execute(pc("control", "monitors").build()) { parseMonitors(it.bodyOrThrow().string()) }

internal suspend fun HubApi.showMonitor(name: String): PcMonitors {
    val body = JSONObject().put("name", name).toString().toRequestBody("application/json".toMediaType())
    return execute(pc("control", "monitors").post(body).build()) { parseMonitors(it.bodyOrThrow().string()) }
}
