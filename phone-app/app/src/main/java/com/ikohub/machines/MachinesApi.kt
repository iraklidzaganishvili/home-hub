package com.ikohub.machines

import com.ikohub.HubApi
import com.ikohub.HubConfig
import com.ikohub.attempt
import com.ikohub.httpErrorMessage
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Request
import okhttp3.Response

/** Reads for the Machines tab. All GETs; nothing here changes anything on a machine. */
internal class MachinesApi(private val config: HubConfig) {
    private val api = HubApi(config)

    private class HttpStatus(val code: Int, message: String) : IOException(message)

    companion object {
        // Short deadline: the tab polls every few seconds, a hung call should just skip a beat.
        private val client by lazy { HubApi.client.newBuilder().callTimeout(7, TimeUnit.SECONDS).build() }
    }

    fun serversRequest(): Request = api.request(config.hub, "api", "machines").build()
    fun sysinfoRequest(): Request = api.pc("sysinfo").build()
    fun healthRequest(): Request = api.pc("health").build()

    private suspend fun get(request: Request): String = suspendCancellableCoroutine { continuation ->
        val call = client.newCall(request)
        continuation.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) = continuation.resumeWithException(e)
            override fun onResponse(call: Call, response: Response) {
                try {
                    val body = response.use {
                        val text = it.body?.string().orEmpty()
                        if (!it.isSuccessful) throw HttpStatus(it.code, httpErrorMessage(it.code, text))
                        text
                    }
                    continuation.resume(body)
                } catch (error: Exception) {
                    continuation.resumeWithException(error)
                }
            }
        })
    }

    suspend fun servers(): Result<List<Machine>> = attempt { parseMachines(get(serversRequest())) }

    /** pc: full stats if the agent has `/api/sysinfo`, else reachability from `/api/health`. */
    suspend fun pc(): Machine {
        val full = attempt { parsePc(get(sysinfoRequest())) }
        full.getOrNull()?.let { return it }
        val notSupported = (full.exceptionOrNull() as? HttpStatus)?.code == 404
        val health = attempt { pcFromHealth(get(healthRequest())) }
        return health.getOrNull()?.let { if (notSupported) it else it.copy(error = full.exceptionOrNull()?.message) }
            ?: offline("pc", "asleep or offline")
    }

    suspend fun refresh(previous: List<Machine>): List<Machine> = coroutineScope {
        val servers = async { servers() }
        val pc = async { pc() }
        merge(previous, servers.await(), pc.await())
    }
}
