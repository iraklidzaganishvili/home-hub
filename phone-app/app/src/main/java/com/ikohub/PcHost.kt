package com.ikohub

import android.content.Context
import com.ikohub.claude.CBoxHealth
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject

/**
 * One side of pc's dual boot: the agent at [url] answered, as [machine] (`pc` = Windows pc-agent, `pc-arch` =
 * the Linux one) serving [features] (`/api/health`; null = an agent too old to list them, a full Windows pc-agent).
 */
internal data class PcSide(val url: String, val machine: String?, val features: List<String>?) {
    fun has(feature: String): Boolean = features?.contains(feature) ?: true

    /** For what is newer than the old agents: only one that says so has it. */
    fun lists(feature: String): Boolean = features?.contains(feature) == true

    /** The booted OS in words, for Settings. */
    val os: String get() = when (machine) {
        null, "pc" -> "Windows"
        "pc-arch" -> "Arch"
        else -> machine
    }
}

/**
 * 1.17.0: pc dual-boots Windows ([HubConfig.pcWindows]) and Arch ([HubConfig.pcArch]); only the booted one answers.
 * The app's "PC" is the side that answered last: every config the app hands out has [HubConfig.pc] = that side's base,
 * so each screen follows a switch with no change of its own. [side] also says what that agent serves (Arch has no
 * screen, video, power, browse or term routes). The last side is kept across launches so a cold start needs no probe.
 */
internal object PcHost {
    /** A probe gives up on a side after this (a powered-off side never answers, it only times out). */
    const val PROBE_MS = 3_500L
    /** How often a watched config re-checks the side while the app is open or Claude's watch runs. */
    const val WATCH_MS = 15_000L
    /** Checks closer together than this are skipped (several collectors share one). */
    private const val FRESH_MS = 10_000L
    /** A failed PC request asks for a check, at most this often. */
    private const val NUDGE_MS = 3_000L

    private val _side = MutableStateFlow<PcSide?>(null)
    val side: StateFlow<PcSide?> = _side.asStateFlow()

    private val mutex = Mutex()
    @Volatile private var checkedAt = 0L
    @Volatile private var store: android.content.SharedPreferences? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val client: OkHttpClient by lazy {
        HubApi.client.newBuilder().connectTimeout(PROBE_MS, TimeUnit.MILLISECONDS)
            .callTimeout(PROBE_MS, TimeUnit.MILLISECONDS).build()
    }

    /** The PC bases to try, Windows first; one base = no dual boot (nothing to probe). */
    fun bases(config: HubConfig): List<String> = listOf(config.pcWindows, config.pcArch).filter(String::isNotBlank).distinct()

    /** [raw] with [HubConfig.pc] = [side]'s base when it is one of [raw]'s, else Windows'. */
    fun apply(raw: HubConfig, side: PcSide?): HubConfig =
        raw.copy(pc = side?.url?.takeIf { it in bases(raw) } ?: raw.pcWindows)

    /** Loads the last side seen (once per process). */
    fun restore(context: Context) {
        if (store != null) return
        val prefs = context.applicationContext.getSharedPreferences("pc_host", Context.MODE_PRIVATE)
        store = prefs
        if (_side.value == null) _side.value = prefs.getString("side", null)?.let(::decode)
    }

    private fun set(side: PcSide) {
        if (_side.value == side) return
        _side.value = side
        store?.edit()?.putString("side", encode(side))?.apply()
    }

    /**
     * Finds the booted side: both bases at once, first answer wins (only one side can be up, and a switch is seen
     * without first waiting out the old side's timeout). Neither answering keeps the last side (the PC may just be
     * asleep or the phone offline).
     */
    suspend fun check(raw: HubConfig, force: Boolean = false, minAgeMs: Long = FRESH_MS) {
        val bases = bases(raw)
        // No dual boot (Arch URL cleared) or other PC settings: a side kept from before must not gate this PC's features.
        if (_side.value?.url?.let { bases.size < 2 || it !in bases } == true) forget()
        if (bases.size < 2) return
        mutex.withLock {
            val now = System.currentTimeMillis()
            if (!force && now - checkedAt < minAgeMs) return
            firstAnswer(raw, bases)?.let(::set)
            checkedAt = System.currentTimeMillis()
        }
    }

    private fun forget() {
        _side.value = null
        store?.edit()?.remove("side")?.apply()
    }

    /** Called with each saved config: drops a side that no longer fits it, and finds one in the background if unknown. */
    fun ensure(raw: HubConfig) {
        val side = _side.value
        if (side == null || bases(raw).size < 2 || side.url !in bases(raw)) scope.launch { runCatching { check(raw) } }
    }

    /** A request to [config]'s PC failed: check soon, in case pc switched OS. */
    fun nudge(config: HubConfig) {
        if (config.pc !in bases(config)) return
        scope.launch { runCatching { check(config, minAgeMs = NUDGE_MS) } }
    }

    private suspend fun firstAnswer(raw: HubConfig, bases: List<String>): PcSide? = coroutineScope {
        if (bases.isEmpty()) return@coroutineScope null
        val answers = Channel<PcSide?>(bases.size)
        val probes = bases.map { base -> launch { answers.send(health(raw, base)) } }
        var found: PcSide? = null
        for (i in bases.indices) {
            found = answers.receive()
            if (found != null) break
        }
        probes.forEach { it.cancel() }
        found
    }

    /** [base]'s side if its agent answers at all (any HTTP status: an error still means that OS is booted). */
    private suspend fun health(raw: HubConfig, base: String): PcSide? {
        val request = runCatching { HubApi(raw.copy(pc = base)).pc("health").build() }.getOrNull() ?: return null
        return suspendCancellableCoroutine { continuation ->
            val call = client.newCall(request)
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) = continuation.resume(null)
                override fun onResponse(call: Call, response: Response) {
                    val side = runCatching {
                        response.use {
                            // Up but refusing (bad token, error): known Arch base = Arch's narrow features, else Windows.
                            if (!it.isSuccessful) return@use if (base == raw.pcArch && base != raw.pcWindows)
                                PcSide(base, "pc-arch", emptyList()) else PcSide(base, null, null)
                            val health = CBoxHealth.parse(it.body?.string().orEmpty())
                            PcSide(base, health.machine, health.features)
                        }
                    }.getOrNull()
                    continuation.resume(side)
                }
            })
        }
    }

    private fun encode(side: PcSide): String = JSONObject().put("url", side.url).put("machine", side.machine ?: JSONObject.NULL)
        .put("features", side.features?.let { JSONArray(it) } ?: JSONObject.NULL).toString()

    private fun decode(raw: String): PcSide? = runCatching {
        val j = JSONObject(raw)
        val features = j.optJSONArray("features")?.let { a -> (0 until a.length()).map { a.getString(it) } }
        PcSide(j.getString("url"), j.optString("machine").takeIf { !j.isNull("machine") && it.isNotBlank() }, features)
    }.getOrNull()
}
