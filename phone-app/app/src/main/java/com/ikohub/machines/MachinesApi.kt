package com.ikohub.machines

import com.ikohub.HubApi
import com.ikohub.HubConfig
import com.ikohub.HttpStatusException
import com.ikohub.attempt
import com.ikohub.bodyOrThrow
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Request

/** Reads for the Machines tab. All GETs; nothing here changes anything on a machine. */
internal class MachinesApi(private val config: HubConfig) {
    private val api = HubApi(config)

    companion object {
        // Short deadlines: the tab polls every few seconds, a hung call should just skip a beat. A machine that is up
        // accepts at once, so a sleeping PC is known after the connect timeout.
        private val client by lazy {
            HubApi.client.newBuilder().connectTimeout(3_500, TimeUnit.MILLISECONDS).callTimeout(7, TimeUnit.SECONDS).build()
        }
    }

    /** The PC base these reads go to: another one = the other OS is booted. */
    val pcUrl: String get() = config.pc

    fun serversRequest(): Request = api.request(config.hub, "api", "machines").build()
    fun sysinfoRequest(): Request = api.pc("sysinfo").build()
    fun healthRequest(): Request = api.pc("health").build()

    /** HubApi.execute also asks PcHost for a side check when the PC doesn't answer (it may have switched OS). */
    private suspend fun get(request: Request): String = api.execute(request, client) { it.bodyOrThrow().string() }

    suspend fun servers(): Result<List<Machine>> = attempt {
        val raw = get(serversRequest())
        withContext(Dispatchers.Default) { parseMachines(raw) }
    }

    /** pc: full stats if the agent has `/api/sysinfo`, else reachability from `/api/health`. */
    suspend fun pc(): Machine {
        val full = attempt {
            val raw = get(sysinfoRequest())
            withContext(Dispatchers.Default) { parsePc(raw) }
        }
        full.getOrNull()?.let { return it }
        val trouble = troubleOf(full.exceptionOrNull())
        // Nobody there: health would only time out as well.
        if (trouble != Trouble.Broken) return offline("pc", trouble)
        return attempt { get(healthRequest()) }.fold({ pcWithoutStats }, { offline("pc", troubleOf(it)) })
    }
}

internal fun troubleOf(error: Throwable?): Trouble = when {
    error is HttpStatusException -> if (error.code == 401 || error.code == 403) Trouble.Refused else Trouble.Broken
    error is IOException -> Trouble.Silent
    else -> Trouble.Broken
}
