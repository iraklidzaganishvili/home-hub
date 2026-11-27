package com.ikohub.term

import com.ikohub.HubApi
import com.ikohub.bodyOrThrow
import java.io.IOException
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject

/**
 * A console target the PC offers (`GET /api/term/targets`): laptop, pi, pc. Fixed on the PC, never chosen here.
 * [status] is the PC's last reachability check: `ok`, `checking`, or a problem (`unreachable`, `hostkey`, `auth`,
 * `missing`, `error`) with a short phone-readable [message]. Older agents send neither: treated as `ok`.
 */
data class TermTargetInfo(val id: String, val name: String, val status: String = "ok", val message: String? = null) {
    /** Worth offering as a tap target: ready, or not checked yet. A problem target can still be opened (ssh shows why). */
    val ready: Boolean get() = status == "ok" || status == "checking"
    /** The line to show under a target that isn't ready, or null. */
    val problem: String? get() = if (ready) null else message ?: "$name isn't reachable from the PC."
}

private val STATUS = Regex("[a-z_]{1,24}")

/** A running console (`ct-*` on the PC). */
data class TermConsole(val id: String, val target: String, val created: Double?)

private val ID = Regex("[A-Za-z0-9_-]{1,64}")

internal fun parseTargets(raw: String): List<TermTargetInfo> =
    JSONObject(raw).optJSONArray("targets").objects().mapNotNull { json ->
        val id = json.optString("id").takeIf { ID.matches(it) } ?: return@mapNotNull null
        val status = json.optString("status").takeIf { STATUS.matches(it) } ?: "ok"
        val message = if (json.isNull("message")) null else json.optString("message").trim().take(200).ifBlank { null }
        TermTargetInfo(id, json.optString("name").ifBlank { id }, status, message)
    }

internal fun parseConsole(json: JSONObject?): TermConsole? {
    json ?: return null
    val id = json.optString("id").takeIf { ID.matches(it) } ?: return null
    val target = json.optString("target").takeIf { ID.matches(it) } ?: return null
    val created = json.opt("created").let { (it as? Number)?.toDouble() }
    return TermConsole(id, target, created)
}

internal fun parseConsoles(raw: String): List<TermConsole> =
    JSONObject(raw).optJSONArray("consoles").objects().mapNotNull(::parseConsole)

private fun JSONArray?.objects(): List<JSONObject> =
    if (this == null) emptyList() else (0 until length()).mapNotNull { optJSONObject(it) }

/** REST + WebSocket requests for pc-agent's `/api/term/...`, using the hub's token and PC URL. */
internal class TermApi(private val api: HubApi) {
    suspend fun targets(): List<TermTargetInfo> =
        api.execute(api.pc("term", "targets").build()) { parseTargets(it.bodyOrThrow().string()) }

    suspend fun consoles(): List<TermConsole> =
        api.execute(api.pc("term", "consoles").build()) { parseConsoles(it.bodyOrThrow().string()) }

    suspend fun create(target: String): TermConsole {
        val body = JSONObject().put("target", target).toString().toRequestBody("application/json".toMediaType())
        return api.execute(api.pc("term", "consoles").post(body).build()) {
            parseConsole(JSONObject(it.bodyOrThrow().string()).optJSONObject("console"))
                ?: throw IOException("The PC sent an invalid console.")
        }
    }

    suspend fun close(id: String) {
        require(ID.matches(id))
        api.execute(api.pc("term", "consoles", id).delete().build()) { }
    }

    /** `ws` request (http URL; OkHttp upgrades it) with the Bearer header. */
    fun socketRequest(target: TermTarget): Request {
        require(ID.matches(target.id)) { "Invalid terminal ID." }
        return api.pc("term", "ws", query = mapOf(target.query)).build()
    }
}
