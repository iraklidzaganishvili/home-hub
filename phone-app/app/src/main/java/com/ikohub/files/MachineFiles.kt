package com.ikohub.files

import com.ikohub.HubApi
import com.ikohub.HubConfig
import com.ikohub.PcEntry
import com.ikohub.bodyOrThrow
import com.ikohub.httpErrorMessage
import com.ikohub.parseSearch
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject

/** Where files are sent to and received from. pc = the user's PC (pc-agent); the others go through hub-api. */
internal enum class FileMachine(val id: String, val label: String, val shares: String, val drop: String) {
    Pc("pc", "pc", "Your PC: user folders and drives", "PhoneDrop"),
    Laptop("laptop", "laptop", "Downloads · saved · Home Hub drop", "Home Hub drop"),
    Pi("pi", "pi", "public · Home Hub drop", "Home Hub drop");

    companion object {
        fun of(id: String?) = entries.firstOrNull { it.id == id } ?: Pc
    }
}

internal enum class Reachability { Unknown, Online, Offline }

/** A fresh id per send (32 hex chars); reused only by that send's automatic retry. */
internal fun newUploadId(): String = java.util.UUID.randomUUID().toString().replace("-", "")

/**
 * Retry an idempotent upload once when the reply timed out (the file may already be saved).
 * [MachineFiles.execute] wraps network failures in a friendlier IOException, so look through
 * the cause chain for the timeout.
 */
internal fun shouldRetryUpload(error: Throwable, attempt: Int, idempotent: Boolean) =
    idempotent && attempt == 0 &&
        generateSequence(error) { it.cause }.take(8).any { it is java.io.InterruptedIOException }

internal data class FoundFile(val entry: PcEntry, val why: String)
internal data class FindResult(val files: List<FoundFile>, val searched: Int, val note: String?)

/**
 * The same browse/download/upload API for every machine: pc keeps the PC agent's
 * `/api/browse/{endpoint}` and `/api/files`, laptop and pi use hub-api's
 * `/api/files/{machine}/{endpoint}` with identical parameters and JSON.
 */
internal class MachineFiles(val config: HubConfig, val machine: FileMachine) {
    val api = HubApi(config)

    fun browse(endpoint: String, path: String? = null, extra: Map<String, String> = emptyMap()): Request.Builder {
        val query = buildMap {
            if (path != null) put("path", path)
            putAll(extra)
        }
        return when (machine) {
            FileMachine.Pc -> api.request(config.pc, "api", "browse", endpoint, query = query)
            else -> api.request(config.hub, "api", "files", machine.id, endpoint, query = query)
        }
    }

    /** [uploadId] (hub-api machines only): a retry with the same id gets the first upload's file back. */
    fun upload(name: String, uploadId: String? = null): Request.Builder = when (machine) {
        FileMachine.Pc -> api.request(config.pc, "api", "files", query = mapOf("name" to name))
        else -> api.request(config.hub, "api", "files", machine.id, "upload",
            query = buildMap { put("name", name); uploadId?.let { put("id", it) } })
    }

    /** Only hub-api uploads are idempotent (by upload id), so only they are retried. */
    val retriesUploads get() = machine != FileMachine.Pc

    fun health(): Request = when (machine) {
        FileMachine.Pc -> api.request(config.pc, "api", "health")
        else -> api.request(config.hub, "api", "files", machine.id, "health")
    }.build()

    fun find(query: String, tzOffsetMinutes: Int): Request {
        val body = JSONObject().put("machine", machine.id).put("query", query).put("tz_offset_min", tzOffsetMinutes)
            .toString().toRequestBody("application/json".toMediaType())
        return api.request(config.hub, "api", "files", "find").post(body).build()
    }

    /** Like [HubApi.execute], with messages that name the machine instead of "Windows". */
    suspend fun <T> execute(request: Request, client: OkHttpClient = HubApi.client, read: (Response) -> T): T =
        suspendCancellableCoroutine { continuation ->
            val call = client.newCall(request)
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    continuation.resumeWithException(
                        if (call.isCanceled()) e else IOException(offlineMessage(machine), e))
                }

                override fun onResponse(call: Call, response: Response) {
                    try {
                        val value = response.use {
                            if (!it.isSuccessful) {
                                val detail = runCatching { it.peekBody(4096).string() }.getOrNull()
                                throw IOException(filesErrorMessage(machine, it.code, detail))
                            }
                            read(it)
                        }
                        continuation.resume(value)
                    } catch (error: Exception) {
                        continuation.resumeWithException(error)
                    }
                }
            })
        }

    suspend fun findFiles(query: String, tzOffsetMinutes: Int): FindResult =
        execute(find(query, tzOffsetMinutes), finderClient) { parseFind(it.bodyOrThrow().string()) }

    companion object {
        /** Sonnet gets up to 60 s on the server, plus listing the machine first. */
        val finderClient: OkHttpClient by lazy {
            HubApi.client.newBuilder().readTimeout(100, TimeUnit.SECONDS).callTimeout(110, TimeUnit.SECONDS).build()
        }
    }
}

internal fun offlineMessage(machine: FileMachine) = "Can't reach ${machine.label}. Check that it's online."

internal fun filesErrorMessage(machine: FileMachine, code: Int, body: String?): String {
    if (machine == FileMachine.Pc) return httpErrorMessage(code, body)
    val detail = body?.let { runCatching { JSONObject(it).optString("error") }.getOrNull() }.orEmpty()
    return when {
        code == 401 -> "Access denied. Check the API token."
        code == 403 && detail.contains("outside the shared folders") -> "That item isn't shared with the phone."
        code == 403 -> "${machine.label} denied access to this item."
        code == 404 && detail.contains("unknown machine") -> "Update the hub server to use ${machine.label}."
        code == 404 -> "The requested item was not found."
        code == 409 && detail.isNotBlank() -> detail.replaceFirstChar { it.uppercase() } + "."
        code == 413 -> "The file is too large (2 GB max)."
        code == 503 && detail.contains("drop folder") -> "The drop folder on ${machine.label} isn't set up yet."
        code == 503 -> offlineMessage(machine)
        code == 504 && detail.isNotBlank() -> detail.replaceFirstChar { it.uppercase() } + "."
        code == 504 -> "${machine.label} took too long to answer."
        code == 400 && detail.isNotBlank() -> "${machine.label} refused the request: $detail."
        else -> "Server returned HTTP $code."
    }
}

/** Parses `POST /api/files/find`; entries go through the same validation as browse results. */
internal fun parseFind(raw: String): FindResult {
    val json = JSONObject(raw)
    val candidates = json.optJSONArray("candidates") ?: JSONArray()
    val why = buildMap {
        for (index in 0 until candidates.length()) {
            val item = candidates.optJSONObject(index) ?: continue
            val path = item.optString("path")
            if (path.isNotEmpty() && path !in this) {
                put(path, item.optString("why").filterNot { it.isISOControl() }.trim().take(140))
            }
        }
    }
    val entries = parseSearch(JSONObject().put("entries", candidates).toString()).entries.filterNot { it.isDir }
    return FindResult(
        entries.map { FoundFile(it, why[it.path].orEmpty()) },
        json.optInt("searched", 0),
        json.optString("note").takeIf { it.isNotBlank() },
    )
}
