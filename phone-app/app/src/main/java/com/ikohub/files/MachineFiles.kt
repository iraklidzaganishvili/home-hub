package com.ikohub.files

import com.ikohub.HubApi
import com.ikohub.HttpStatusException
import com.ikohub.HubConfig
import com.ikohub.PcEntry
import com.ikohub.baseUrl
import com.ikohub.bodyOrThrow
import com.ikohub.callFor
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
internal enum class FileMachine(val id: String, val label: String, val drop: String) {
    Pc("pc", "pc", "PhoneDrop"),
    Laptop("laptop", "laptop", "home hub drop"),
    Pi("pi", "pi", "home hub drop");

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
            val call = client.callFor(request)
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (call.isCanceled()) return continuation.resumeWithException(e)
                    // pc may have switched between Windows and Arch: let PcHost look now.
                    if (machine == FileMachine.Pc) api.pcUnreachable(request)
                    continuation.resumeWithException(IOException(unreachableMessage(request), e))
                }

                override fun onResponse(call: Call, response: Response) {
                    try {
                        val value = response.use {
                            if (!it.isSuccessful) {
                                val detail = runCatching { it.peekBody(4096).string() }.getOrNull()
                                throw HttpStatusException(it.code, filesErrorMessage(machine, it.code, detail))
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

    /** pi's files, and Sonnet for every machine, go through the hub server on laptop: name the one that is silent. */
    private fun unreachableMessage(request: Request): String {
        val viaHub = request.url.host == runCatching { baseUrl(config.hub).host }.getOrNull()
        return if (viaHub && (machine != FileMachine.Laptop)) "Can't reach the hub server on laptop. Check that it's online."
            else offlineMessage(machine)
    }

    suspend fun findFiles(query: String, tzOffsetMinutes: Int): FindResult =
        execute(find(query, tzOffsetMinutes), finderClient) { parseFind(it.bodyOrThrow().string()) }

    companion object {
        /** An answer takes 2 to 5 s; the server gives up on Sonnet after 60 s, plus listing the machine first. */
        val finderClient: OkHttpClient by lazy {
            HubApi.client.newBuilder().readTimeout(100, TimeUnit.SECONDS).callTimeout(110, TimeUnit.SECONDS).build()
        }
    }
}

internal fun offlineMessage(machine: FileMachine) = "Can't reach ${machine.label}. Check that it's online."

/** The server's own `{"error": ...}` as a sentence, or null when it is a code ("not_found") or not meant for people. */
private fun serverSentence(detail: String): String? = detail.trim().takeIf { ' ' in it && it.length <= 240 && '<' !in it }
    ?.replaceFirstChar { it.uppercase() }?.let { if (it.last() in ".!?") it else "$it." }

/**
 * What went wrong, for every machine: a friendly line for the known answers, else the server's own sentence, else one
 * that says what to do. Never a bare HTTP code.
 */
internal fun filesErrorMessage(machine: FileMachine, code: Int, body: String?): String {
    val detail = body?.let { runCatching { JSONObject(it).optString("error") }.getOrNull() }.orEmpty()
    val sentence = serverSentence(detail)
    return when (code) {
        401 -> "Access denied. Check the API token."
        403 -> if (detail.contains("outside the shared folders")) "That item isn't shared with the phone."
            else "${machine.label} denied access to this item."
        404 -> if (detail.contains("unknown machine")) "Update the hub server to use ${machine.label}."
            else "That item isn't on ${machine.label} any more."
        409 -> if (detail.contains("in use by")) "The file is in use by another program."
            else sentence ?: "${machine.label} is busy with another request."
        413 -> if (detail.contains("preview")) "The image is too large to preview." else "The file is too large (2 GB max)."
        501, 502, 503, 504 -> when {
            detail.contains("drop folder") -> "The drop folder on ${machine.label} isn't set up yet."
            detail.contains("is not reachable") -> offlineMessage(machine)
            detail.startsWith("the machine ") -> "${machine.label} ${detail.removePrefix("the machine ")}."
            sentence != null -> sentence
            code == 501 -> "${machine.label} needs an update before it can do this."
            code == 503 -> offlineMessage(machine)
            code == 504 -> "${machine.label} took too long to answer."
            else -> "${machine.label} stopped answering. Try again."
        }
        400 -> if (detail.isNotBlank()) "${machine.label} refused the request: $detail." else "${machine.label} refused the request."
        else -> sentence ?: "Something went wrong on ${machine.label}. Try again."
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
