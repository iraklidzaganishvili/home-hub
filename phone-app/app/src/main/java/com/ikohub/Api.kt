package com.ikohub

import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject

/** [hub] = the home server (machines list, Wake-on-LAN, files on the other machines, app updates); [pc] = pc-agent. */
internal data class HubConfig(val hub: String, val pc: String, val token: String) {
    companion object {
        val defaults get() = HubConfig(BuildConfig.HUB_URL, BuildConfig.PC_URL, BuildConfig.API_TOKEN)
    }
}

internal fun baseUrl(value: String): HttpUrl {
    val url = value.trim().toHttpUrlOrNull()
    require(url != null && url.username.isEmpty() && url.password.isEmpty() &&
        url.query == null && url.fragment == null &&
        (url.scheme == "https" || url.host.isTailnetAddress())
    ) { "Use an HTTPS URL or a Tailscale IP over HTTP." }
    return url
}

private fun String.isTailnetAddress(): Boolean {
    val octets = split('.').map { it.toIntOrNull() }
    return (octets.size == 4 && octets[0] == 100 && octets[1] in 64..127) ||
        (contains(':') && startsWith("fd7a:115c:a1e0:"))
}

internal class HubApi(private val config: HubConfig) {
    companion object {
        val client = OkHttpClient.Builder()
            .followRedirects(false)
            .followSslRedirects(false)
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .pingInterval(15, TimeUnit.SECONDS)
            .retryOnConnectionFailure(false)
            .build()

        /**
         * Uploads wait for the machine to sync and name the file: hub-api allows 120 s for that
         * plus 25 s for the reply, so the phone must wait longer than that before giving up.
         */
        const val UPLOAD_READ_TIMEOUT_S = 180L
        val uploadClient: OkHttpClient = client.newBuilder()
            .readTimeout(UPLOAD_READ_TIMEOUT_S, TimeUnit.SECONDS)
            .writeTimeout(60, TimeUnit.SECONDS)
            .build()
    }

    fun request(base: String, vararg segments: String, query: Map<String, String> = emptyMap()): Request.Builder {
        val url = baseUrl(base).newBuilder().apply {
            for (segment in segments) addPathSegment(segment)
            for ((name, value) in query) addQueryParameter(name, value)
        }.build()
        val token = config.token.trim()
        require(token.isNotEmpty() && token.all { it in '!'..'~' }) { "Set a valid API token in Settings." }
        return Request.Builder().url(url).header("Authorization", "Bearer $token")
    }

    fun pc(vararg segments: String, query: Map<String, String> = emptyMap()): Request.Builder =
        request(config.pc, "api", *segments, query = query)

    suspend fun <T> execute(request: Request, read: (Response) -> T): T =
        suspendCancellableCoroutine { continuation ->
            val call = client.newCall(request)
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    continuation.resumeWithException(e)
                }

                override fun onResponse(call: Call, response: Response) {
                    try {
                        val value = response.use {
                            if (!it.isSuccessful) {
                                val detail = runCatching { it.peekBody(4096).string() }.getOrNull()
                                throw IOException(httpErrorMessage(it.code, detail))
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
}

/** A user-facing message for a failed request; [body] is the server's `{"error": ...}` JSON, if any. */
internal fun httpErrorMessage(code: Int, body: String?): String {
    val detail = body?.let { runCatching { JSONObject(it).optString("error") }.getOrNull() }.orEmpty()
    return when {
        code == 401 -> "Access denied. Check the API token."
        code == 403 && detail.contains("outside the shared folders") -> "That item isn't shared with the phone."
        code == 403 -> "Windows denied access to this item."
        code == 404 -> "The requested item was not found."
        code == 409 && detail.contains("in use") -> "The file is in use by another program."
        code == 409 && detail.isNotBlank() -> detail.replaceFirstChar { it.uppercase() } + "."
        code == 409 -> "The PC is busy with another request."
        code == 400 && detail.isNotBlank() -> "The PC refused the request: $detail."
        else -> "Server returned HTTP $code."
    }
}

internal fun Response.bodyOrThrow() = body ?: throw IOException("The server returned an empty response.")

internal inline fun <T> attempt(block: () -> T): Result<T> =
    try {
        Result.success(block())
    } catch (cancel: CancellationException) {
        throw cancel
    } catch (error: Exception) {
        Result.failure(error)
    }

internal enum class MouseButton(val code: String) { Left("l"), Right("r"), Middle("m") }
internal enum class ModifierKey(val code: String, val label: String) {
    Ctrl("ctrl", "Ctrl"), Alt("alt", "Alt"), Shift("shift", "Shift"), Win("win", "Win")
}

internal object InputEvent {
    private fun event(type: String, fill: JSONObject.() -> Unit): String =
        JSONObject().put("t", type).apply(fill).toString()

    fun abs(x: Float, y: Float) = event("abs") {
        put("x", x.coerceIn(0f, 1f).toDouble())
        put("y", y.coerceIn(0f, 1f).toDouble())
    }

    fun rel(dx: Int, dy: Int) = event("rel") { put("dx", dx); put("dy", dy) }
    fun scroll(dx: Int, dy: Int) = event("scroll") { put("dx", dx); put("dy", dy) }
    fun click(button: MouseButton) = button("click", button)
    fun down(button: MouseButton) = button("down", button)
    fun up(button: MouseButton) = button("up", button)
    private fun button(type: String, button: MouseButton) = event(type) { put("b", button.code) }
    fun key(key: String, mods: Set<ModifierKey>) = event("key") {
        put("k", key)
        put("mods", JSONArray(ModifierKey.entries.filter { it in mods }.map { it.code }))
    }
    fun text(text: String) = event("text") { put("s", text) }
}

// PC file browser (read-only): /api/browse/{roots,list,search,file,thumb}.

internal data class PcRoot(val name: String, val path: String, val drive: Boolean, val free: Long?, val total: Long?)
internal data class PcEntry(val name: String, val path: String, val size: Long, val modified: Long?,
    val isDir: Boolean, val kind: String, val thumb: Boolean, val ver: String? = null)
internal data class PcCrumb(val name: String, val path: String)
internal data class PcListing(val path: String, val crumbs: List<PcCrumb>, val entries: List<PcEntry>,
    val truncated: Boolean)
internal data class PcSearch(val entries: List<PcEntry>, val truncated: Boolean)

private fun validEntryName(name: String) = name.isNotBlank() && name != "." && name != ".." &&
    name.none { it == '/' || it == '\\' || it.isISOControl() }

private fun validPcPath(path: String) = path.isNotBlank() && path.length <= 4096 && path.none { it.isISOControl() }

internal fun parseRoots(raw: String): List<PcRoot> = JSONArray(raw).objects().mapNotNull { json ->
    val name = json.string("name") ?: return@mapNotNull null
    val path = json.string("path")?.takeIf(::validPcPath) ?: return@mapNotNull null
    PcRoot(name, path, json.string("kind") == "drive", json.integer("free"), json.integer("total"))
}.distinctBy(PcRoot::path)

private fun parseEntries(array: JSONArray?): List<PcEntry> = array?.objects().orEmpty().mapNotNull { json ->
    val name = json.string("name")?.takeIf(::validEntryName) ?: return@mapNotNull null
    val path = json.string("path")?.takeIf(::validPcPath) ?: return@mapNotNull null
    val dir = json.optBoolean("is_dir", false)
    PcEntry(name, path, json.integer("size")?.coerceAtLeast(0) ?: 0, json.integer("mtime")?.takeIf { it > 0 },
        dir, json.string("kind") ?: if (dir) "dir" else "file", !dir && json.optBoolean("thumb", false),
        json.string("ver")?.take(128))
}.distinctBy(PcEntry::path)

internal fun parseListing(raw: String): PcListing {
    val json = JSONObject(raw)
    val crumbs = json.optJSONArray("crumbs")?.objects().orEmpty().mapNotNull { crumb ->
        val name = crumb.string("name") ?: return@mapNotNull null
        PcCrumb(name, crumb.string("path")?.takeIf(::validPcPath) ?: return@mapNotNull null)
    }
    val path = json.string("path")?.takeIf(::validPcPath) ?: throw IOException("The PC sent an invalid folder.")
    return PcListing(path, crumbs, parseEntries(json.optJSONArray("entries")), json.optBoolean("truncated", false))
}

internal fun parseSearch(raw: String): PcSearch = JSONObject(raw).let {
    PcSearch(parseEntries(it.optJSONArray("entries")), it.optBoolean("truncated", false))
}

/** Requests for the browse API; the PC path always travels as the `path` query parameter. */
internal fun HubApi.browse(endpoint: String, path: String? = null, extra: Map<String, String> = emptyMap()) =
    pc("browse", endpoint, query = buildMap {
        if (path != null) put("path", path)
        putAll(extra)
    })
