package com.ikohub.claude

import com.ikohub.HubApi
import com.ikohub.HubConfig
import com.ikohub.callFor
import com.ikohub.httpErrorMessage
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.channels.trySendBlocking
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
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

/**
 * The Claude box routes on pc (pc-agent `/api/cbox/...` and the console part of `/api/term/...`), bearer auth via
 * [HubApi]. Seam ([CBoxService]) so the model is testable without a network.
 */
internal interface CBoxService {
    suspend fun sessions(archived: Boolean = false): CBoxSessionList
    /** Snapshot, or an older page: messages with seq < [before], at most [limit], plus `has_more`. */
    suspend fun session(id: String, before: Int? = null, limit: Int? = null): CBoxSnapshot
    /** `{session, message}`: [CBoxReply.message] is the first message's PC copy (with its delivery state). */
    suspend fun create(cwd: String, model: String?, effort: String?, text: String?, clientId: String? = null): CBoxReply
    suspend fun patch(id: String, title: String? = null, archived: Boolean? = null): CBoxSession
    /**
     * `{session, message}`: [CBoxReply.message] is the PC's copy of what was sent (pending / delivered / failed).
     * [attachmentIds] are PhoneDrop file names (uploaded through `/api/files` first); the PC adds their
     * `[attached: <path>]` lines to the text itself (400 `bad_attachment` for an unknown one).
     */
    suspend fun send(id: String, text: String, clientId: String? = null, attachmentIds: List<String> = emptyList()): CBoxReply
    suspend fun interrupt(id: String): CBoxSession
    suspend fun keys(id: String, keys: List<String>): CBoxSession
    /**
     * A quick key tapped on the card of revision [cardRev] (null: a card without one): the PC types it only while
     * that card's dialog is still on its screen (409 `stale_prompt` otherwise, nothing typed).
     */
    suspend fun screenKeys(id: String, keys: List<String>, cardRev: Long?): CBoxSession = keys(id, keys)
    /** A prompt card choice: 409 `stale_prompt` when the pane's prompt is no longer [revision]. */
    suspend fun choose(id: String, revision: Long, optionId: String): CBoxSession
    /** Opens the WezTerm viewer on pc (only on the user's tap; nothing pops up by itself). */
    suspend fun show(id: String): CBoxSession
    /** 202 `closing` (the session, if the reply carries it), or 500 `close_failed`. */
    suspend fun close(id: String): CBoxSession?
    suspend fun resume(id: String): CBoxSession
    /**
     * ⋮ → End session (reference app parity): the PC kills Claude's whole process tree at once (claude.exe and everything it
     * started) and closes its tab in the PC's WezTerm mux, and the chat is archived, so its tab goes on every client
     * (History keeps it). Idempotent. Returns the archived session. Errors: 500 `close_failed` (retry is safe), 409 `busy`.
     * Default (fakes) = archive, which is what an older PC does too.
     */
    suspend fun end(id: String): CBoxSession = patch(id, archived = true)
    /** Top-level `viewer_available` of `/api/health` (the source of truth for "Open on PC"), null when absent. */
    suspend fun viewerAvailable(): Boolean?
    /** `GET /cbox/events?after=`: emits `connected` first, ends or throws when the connection drops. */
    fun events(after: String?): Flow<CBoxStreamItem>

    /** 1.6.4 K8: the session's "/" commands (`GET .../commands`; the PC caches per folder for a minute, [fresh] skips
     *  that). Fakes that don't implement it fail the fetch: the popup shows "Couldn't load commands". */
    suspend fun commands(id: String, fresh: Boolean = false): CBoxSlashList = throw IOException("commands not supported")

    /** One tool call of the chat in full (`GET .../tools/{toolId}`, pc-transcript agents; older ones 404). Fakes fail. */
    suspend fun tool(id: String, toolId: String): CBoxToolDetail = throw IOException("tool output not supported")

    /**
     * 1.10.1: `GET /cbox/usage`, the status line's numbers (weekly usage, per-chat context / cache / spend). An older
     * pc-agent answers 404 (the feature stays hidden); fakes that don't implement it do the same.
     */
    suspend fun usage(): CBoxUsage = throw CBoxHttpException(404, "not_found", "usage not supported")
}

internal class CBoxHttp(config: HubConfig) : CBoxService {
    private val hub = HubApi(config)

    companion object {
        private val json = "application/json".toMediaType()
        /** Create/send/resume wait for claude.exe to start on pc. */
        private val slowClient: OkHttpClient = HubApi.client.newBuilder().readTimeout(60, TimeUnit.SECONDS).build()
        /** Heartbeats every 15 s: anything idle past 45 s is a dead stream. */
        private val streamClient: OkHttpClient = HubApi.client.newBuilder()
            .readTimeout(45, TimeUnit.SECONDS).pingInterval(0, TimeUnit.SECONDS).build()

        fun errorText(code: Int, body: String?) = cboxError(code, body) ?: httpErrorMessage(code, body)
    }

    private fun safe(id: String) = id.replace('/', '_')
    private fun cbox(vararg s: String, query: Map<String, String> = emptyMap()) = hub.pc("cbox", *s, query = query)

    private suspend fun <T> fetch(request: Request, client: OkHttpClient = HubApi.client, read: (String) -> T): T =
        suspendCancellableCoroutine { cont ->
            val call = client.callFor(request)
            cont.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (!call.isCanceled()) hub.pcUnreachable(request)
                    cont.resumeWithException(e)
                }
                override fun onResponse(call: Call, response: Response) {
                    try {
                        val value = response.use {
                            val body = it.body?.string().orEmpty()
                            if (!it.isSuccessful) {
                                val head = body.take(4096)
                                throw CBoxHttpException(it.code, cboxErrorCode(head), errorText(it.code, head))
                            }
                            read(body)
                        }
                        cont.resume(value)
                    } catch (e: Exception) {
                        cont.resumeWithException(if (e is IOException) e else IOException("Unexpected reply from the PC.", e))
                    }
                }
            })
        }

    private fun Request.Builder.postJson(body: String) = post(body.toRequestBody(json)).build()

    /**
     * `GET /cbox/sessions`: the live list asks for the PC's own chats too (`computer=1`, 1.9.0; older agents ignore
     * it, and without it a 1.9.0 agent leaves them out for older apps). The archived list never has them.
     */
    internal fun sessionsRequest(archived: Boolean): Request =
        cbox("sessions", query = if (archived) mapOf("archived" to "1") else mapOf("computer" to "1")).build()
    override suspend fun sessions(archived: Boolean) = fetch(sessionsRequest(archived), read = CBoxJson::sessionList)

    /** `GET /cbox/sessions/{id}`: `computer=1` so a 1.9.0 agent serves PC chats (and `source`); older agents ignore it. */
    internal fun sessionRequest(id: String, before: Int?, limit: Int?): Request {
        val q = buildMap { before?.let { put("before", "$it") }; limit?.let { put("limit", "$it") }; put("computer", "1") }
        return cbox("sessions", safe(id), query = q).build()
    }
    override suspend fun session(id: String, before: Int?, limit: Int?): CBoxSnapshot =
        fetch(sessionRequest(id, before, limit), read = CBoxJson::snapshot)

    override suspend fun create(cwd: String, model: String?, effort: String?, text: String?, clientId: String?) =
        fetch(cbox("sessions").postJson(CBoxJson.create(cwd, model, effort, text, clientId)), slowClient, CBoxJson::reply)

    override suspend fun patch(id: String, title: String?, archived: Boolean?) =
        fetch(cbox("sessions", safe(id)).patch(CBoxJson.patch(title, archived).toRequestBody(json)).build(), read = CBoxJson::sessionBox)

    override suspend fun send(id: String, text: String, clientId: String?, attachmentIds: List<String>) =
        fetch(cbox("sessions", safe(id), "send").postJson(cboxSendBody(text, clientId, attachmentIds)), slowClient, CBoxJson::reply)

    override suspend fun choose(id: String, revision: Long, optionId: String) =
        fetch(cbox("sessions", safe(id), "prompt").postJson(CBoxJson.promptChoice(revision, optionId)), read = CBoxJson::sessionBox)

    override suspend fun keys(id: String, keys: List<String>) =
        fetch(cbox("sessions", safe(id), "keys").postJson(CBoxJson.keys(keys)), read = CBoxJson::sessionBox)

    override suspend fun screenKeys(id: String, keys: List<String>, cardRev: Long?) =
        fetch(cbox("sessions", safe(id), "keys").postJson(CBoxJson.keys(keys, cardRev)), read = CBoxJson::sessionBox)

    private suspend fun action(id: String, name: String, client: OkHttpClient = HubApi.client) =
        fetch(cbox("sessions", safe(id), name).postJson("{}"), client, CBoxJson::sessionBox)

    override suspend fun interrupt(id: String) = action(id, "interrupt")
    override suspend fun show(id: String) = action(id, "show", slowClient)
    override suspend fun close(id: String) =
        fetch(cbox("sessions", safe(id), "close").postJson("{}"), read = CBoxJson::sessionBoxOrNull)
    override suspend fun resume(id: String) = action(id, "resume", slowClient)
    /** `GET /cbox/sessions/{id}/commands[?fresh=1]` (built separately so tests can check it without a network). */
    internal fun commandsRequest(id: String, fresh: Boolean): Request =
        cbox("sessions", safe(id), "commands", query = buildMap { if (fresh) put("fresh", "1"); put("computer", "1") }).build()
    override suspend fun commands(id: String, fresh: Boolean) = fetch(commandsRequest(id, fresh), read = CBoxSlashList::parse)
    /** `GET /cbox/sessions/{id}/tools/{toolId}?computer=1` (PC chats need it; phone chats ignore it, like the snapshot). */
    internal fun toolRequest(id: String, toolId: String): Request =
        cbox("sessions", safe(id), "tools", safe(toolId), query = mapOf("computer" to "1")).build()
    override suspend fun tool(id: String, toolId: String) = fetch(toolRequest(id, toolId), read = CBoxJson::toolDetail)
    /** `POST /cbox/sessions/{id}/end` (built separately so tests can check it without a network). */
    internal fun endRequest(id: String): Request = cbox("sessions", safe(id), "end").postJson("{}")
    override suspend fun end(id: String): CBoxSession =
        cboxEndOrArchive({ fetch(endRequest(id), slowClient, CBoxJson::sessionBox) }, { patch(id, archived = true) })
    override suspend fun viewerAvailable() = fetch(hub.pc("health").build(), read = CBoxJson::viewerAvailable)
    /** `GET /cbox/usage` (built separately so tests can check it without a network). */
    internal fun usageRequest(): Request = cbox("usage").build()
    override suspend fun usage(): CBoxUsage = fetch(usageRequest(), read = CBoxUsageJson::parse)

    /**
     * The SSE stream, read on OkHttp's thread. Cancelling the collector cancels the call at once (awaitClose), so a
     * left screen never holds one of the PC's stream slots until a blocking read happens to return. `connected` is
     * emitted after the first body line (the PC's `retry:` preamble), i.e. once the PC has fixed the stream's start.
     */
    /** `GET /cbox/events[?after=]&computer=1`: events of the PC's own chats included (see [sessionsRequest]). */
    internal fun eventsRequest(after: String?): Request {
        val builder = cbox("events", query = buildMap { after?.let { put("after", it) }; put("computer", "1") })
            .header("Accept", "text/event-stream").header("Cache-Control", "no-cache")
        after?.let { builder.header("Last-Event-ID", it) }
        return builder.build()
    }

    override fun events(after: String?): Flow<CBoxStreamItem> = callbackFlow {
        val call = streamClient.newCall(eventsRequest(after))
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) { close(e) }
            override fun onResponse(call: Call, response: Response) {
                try {
                    response.use {
                        if (!it.isSuccessful) {
                            val head = runCatching { it.peekBody(4096).string() }.getOrNull()
                            throw CBoxHttpException(it.code, cboxErrorCode(head), errorText(it.code, head))
                        }
                        val source = it.body?.source() ?: throw IOException("The PC returned an empty stream.")
                        val parser = SseParser()
                        var first = true
                        while (true) {
                            val line = source.readUtf8Line() ?: break
                            if (first) {
                                first = false
                                if (trySendBlocking(CBoxStreamItem.connected).isFailure) return
                            }
                            for (item in CBoxStreamItem.decode(parser.feed(line + "\n"))) {
                                if (trySendBlocking(item).isFailure) return
                            }
                        }
                    }
                    close()
                } catch (e: Exception) {
                    close(if (e is IOException) e else IOException("Unexpected reply from the PC.", e))
                }
            }
        })
        awaitClose { call.cancel() }
    }
}

/** `POST /sessions/{id}/send` body: [CBoxJson.send], plus `attachment_ids` when there are any (as the PC reads them). */
internal fun cboxSendBody(text: String, clientId: String?, attachmentIds: List<String>): String {
    val body = JSONObject(CBoxJson.send(text, clientId))
    if (attachmentIds.isNotEmpty()) body.put("attachment_ids", JSONArray(attachmentIds))
    return body.toString()
}

/**
 * End session with a fallback: [end] (the PC's `end` action), or [archive] when the PC answers 404 (older than 1.6.4:
 * no such action; archiving closes Claude too). An unknown session 404s the same way and the archive then fails with
 * that same 404. Every other failure (500 `close_failed`, 409 `busy`, network) is thrown as it is.
 */
internal suspend fun cboxEndOrArchive(end: suspend () -> CBoxSession, archive: suspend () -> CBoxSession): CBoxSession =
    try {
        end()
    } catch (e: CBoxHttpException) {
        if (e.code != 404) throw e
        archive()
    }
