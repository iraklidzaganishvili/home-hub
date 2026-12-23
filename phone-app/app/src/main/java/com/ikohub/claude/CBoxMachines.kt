package com.ikohub.claude

import android.content.Context
import com.ikohub.BuildConfig
import com.ikohub.HubApi
import com.ikohub.HubConfig
import com.ikohub.bodyOrThrow
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withContext
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import org.json.JSONObject

/*
 * 1.9.2 "Run on": a new chat runs on the user's PC (pc-agent on pc, as before) or on laptop (the same pc-agent in
 * cbox-only mode, `CBOX_LAPTOP_URL`, same bearer token). [CBoxRouter] is the model's [CBoxService]: it sends every
 * per-session call to the machine that owns the session, merges both machines' lists and event streams, and keeps
 * the PC-only behaviour as it was (the PC is the primary: its errors surface exactly as before).
 */

/** The fixed machine list, in picker order. [id] is the persisted / wire name. */
internal enum class CBoxMachine(val id: String, val label: String) {
    Pc("pc", "Your PC"),
    Laptop("laptop", "laptop");

    companion object {
        fun of(id: String?): CBoxMachine? = entries.firstOrNull { it.id == id }
    }
}

/** The machine's connection settings: the PC's are the app's own; laptop swaps the base URL, same token. */
internal fun cboxMachineConfig(base: HubConfig, machine: CBoxMachine, laptopUrl: String = BuildConfig.CBOX_LAPTOP_URL): HubConfig =
    when (machine) {
        CBoxMachine.Pc -> base
        // Its own single base (1.17.0: not pc's dual-boot pair).
        CBoxMachine.Laptop -> HubConfig(base.hub, laptopUrl, base.token)
    }

/** `GET /api/health`: `viewerAvailable` (old), plus 1.9.2's optional `machine` / `features` (null when absent). */
internal data class CBoxHealth(val viewerAvailable: Boolean? = null, val machine: String? = null, val features: List<String>? = null) {
    /** An agent that doesn't list features (older than 1.9.2) is a full pc-agent, Claude box included. */
    val hasCbox get() = features?.contains("cbox") ?: true

    companion object {
        fun parse(raw: String): CBoxHealth {
            val j = runCatching { JSONObject(raw) }.getOrNull() ?: return CBoxHealth()
            val viewer = if (j.has("viewerAvailable") && !j.isNull("viewerAvailable")) j.optBoolean("viewerAvailable") else null
            val machine = j.optString("machine", "").takeIf { j.has("machine") && !j.isNull("machine") && it.isNotBlank() }
            val features = j.optJSONArray("features")?.let { a -> (0 until a.length()).mapNotNull { a.optString(it, null)?.takeIf(String::isNotBlank) } }
            return CBoxHealth(viewer, machine, features)
        }
    }
}

/** Whether a machine can take a new chat. [reason] is the short line under a disabled chip. */
internal sealed class CBoxReach {
    data object Unknown : CBoxReach()
    data class Up(val health: CBoxHealth) : CBoxReach()
    data class Down(val reason: String) : CBoxReach()

    val usable get() = this !is Down

    companion object {
        fun of(health: CBoxHealth): CBoxReach = if (health.hasCbox) Up(health) else Down("no Claude box there")
        fun of(e: Throwable): CBoxReach = Down(
            when {
                e is CBoxHttpException && (e.code == 401 || e.code == 403) -> "access denied"
                e is CBoxHttpException && e.code == 404 -> "agent not installed"
                else -> "offline"
            })
    }
}

/** Persisted picker choice + `sessionId → machine` (only non-PC entries are stored: unknown ids are the PC's). */
internal interface CBoxMachinePrefs {
    fun picked(): String?
    fun setPicked(id: String)
    fun routes(): Map<String, String>
    fun setRoutes(routes: Map<String, String>)

    class Memory : CBoxMachinePrefs {
        private var picked: String? = null
        private var routes: Map<String, String> = emptyMap()
        override fun picked() = picked
        override fun setPicked(id: String) { picked = id }
        override fun routes() = routes
        override fun setRoutes(routes: Map<String, String>) { this.routes = routes }
    }

    class Shared(context: Context) : CBoxMachinePrefs {
        private val prefs = context.applicationContext.getSharedPreferences("cbox_machines", Context.MODE_PRIVATE)
        override fun picked(): String? = prefs.getString("picked", null)
        override fun setPicked(id: String) = prefs.edit().putString("picked", id).apply()
        override fun routes(): Map<String, String> = runCatching {
            val j = JSONObject(prefs.getString("routes", null) ?: return emptyMap())
            j.keys().asSequence().associateWith { j.getString(it) }
        }.getOrDefault(emptyMap())
        override fun setRoutes(routes: Map<String, String>) =
            prefs.edit().putString("routes", JSONObject(routes as Map<*, *>).toString()).apply()
    }
}

/**
 * SSE cursor of the merged stream. The PC's part alone while laptop never sent an event id (so a PC-only app keeps
 * exactly the PC's cursor); `<pc>\u0001L<laptop>` once it did. Each agent only ever sees its own part.
 */
internal object CBoxCursor {
    private const val SEP = "\u0001L"
    fun join(pc: String?, laptop: String?): String? = if (laptop == null) pc else pc.orEmpty() + SEP + laptop
    fun split(cursor: String?): Pair<String?, String?> {
        if (cursor == null) return null to null
        val i = cursor.indexOf(SEP)
        if (i < 0) return cursor to null
        return cursor.substring(0, i).ifEmpty { null } to cursor.substring(i + SEP.length).ifEmpty { null }
    }
}

/**
 * Two machines behind one [CBoxService]. [clients] has the PC's client (required) and laptop's.
 * [health] reads a machine's `/api/health` (injectable for tests).
 */
internal class CBoxRouter(
    private val clients: Map<CBoxMachine, CBoxService>,
    private val prefs: CBoxMachinePrefs = CBoxMachinePrefs.Memory(),
    private val health: suspend (CBoxMachine) -> CBoxHealth = { throw IOException("no health check") },
    private val laptopTimeoutMs: Long = LAPTOP_TIMEOUT_MS,
    private val laptopRetryMs: Long = 5_000L,
    private val laptopGraceMs: Long = LAPTOP_GRACE_MS,
    private val background: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
) : CBoxService {
    private val pc = clients.getValue(CBoxMachine.Pc)
    /** Insertion-ordered (oldest first) so the persisted map can drop its oldest ids; guarded by itself. */
    private val routes = LinkedHashMap<String, CBoxMachine>().apply {
        prefs.routes().forEach { (id, m) -> CBoxMachine.of(m)?.takeIf { it != CBoxMachine.Pc }?.let { put(id, it) } }
    }
    /** Last good list per (machine, archived): a machine that fails a refresh keeps its rows instead of blanking. */
    private val lastLists = ConcurrentHashMap<Pair<CBoxMachine, Boolean>, CBoxSessionList>()

    private val _picked = MutableStateFlow(CBoxMachine.of(prefs.picked())?.takeIf { it in clients } ?: CBoxMachine.Pc)
    /** The "Run on" choice: last used, persisted. */
    val picked: StateFlow<CBoxMachine> = _picked.asStateFlow()

    /**
     * 1.9.3 (the user: a new chat was "way too slow"): the machines whose stream is connected right now, and a wake-up per
     * machine. A create that reached a machine whose stream is waiting out a retry ends that wait at once, so the new
     * chat's `starting` → `idle` and Claude's reply don't sit behind a 5 s (laptop) / up to 15 s (PC) retry.
     */
    private val streaming: MutableSet<CBoxMachine> = ConcurrentHashMap.newKeySet()
    private val wakes = CBoxMachine.entries.associateWith { Channel<Unit>(Channel.CONFLATED) }

    /** Ends [m]'s stream retry wait now, unless its stream is connected. */
    private fun wake(m: CBoxMachine) { if (m !in streaming) wakes.getValue(m).trySend(Unit) }

    /** Waits up to [ms] for a retry, or less if [wake] came. */
    private suspend fun retryWait(m: CBoxMachine, ms: Long) { withTimeoutOrNull(ms) { wakes.getValue(m).receive() } }

    /** [m]'s stream connected: a wake-up left over from before is stale. */
    private fun connected(m: CBoxMachine) { streaming += m; wakes.getValue(m).tryReceive() }

    private val _reach = MutableStateFlow(clients.keys.associateWith { CBoxReach.Unknown as CBoxReach })
    val reach: StateFlow<Map<CBoxMachine, CBoxReach>> = _reach.asStateFlow()

    /** laptop's own list data (its folders and live cap), for the new-chat sheet. */
    private val _laptopList = MutableStateFlow<CBoxSessionList?>(null)
    val laptopList: StateFlow<CBoxSessionList?> = _laptopList.asStateFlow()

    val machines: List<CBoxMachine> get() = CBoxMachine.entries.filter { it in clients }

    fun pick(machine: CBoxMachine) {
        if (machine !in clients) return
        _picked.value = machine
        _fellBackFrom.value = null
        prefs.setPicked(machine.id)
    }

    /** After a health check: a down saved pick runs on a reachable PC instead (said in the footnote); back up = back. */
    private fun fallBack() {
        val saved = CBoxMachine.of(prefs.picked())?.takeIf { it in clients } ?: CBoxMachine.Pc
        val reach = _reach.value
        if (saved != CBoxMachine.Pc && reach[saved] is CBoxReach.Down && reach[CBoxMachine.Pc] is CBoxReach.Up) {
            _picked.value = CBoxMachine.Pc
            _fellBackFrom.value = saved
        } else {
            _picked.value = saved
            _fellBackFrom.value = null
        }
    }

    /**
     * The saved pick while the sheet's last health check found it down and the PC up: the sheet then runs the chat on
     * the PC and its footnote says why. Not persisted (the saved pick returns once that machine is back).
     */
    private val _fellBackFrom = MutableStateFlow<CBoxMachine?>(null)
    val fellBackFrom: StateFlow<CBoxMachine?> = _fellBackFrom.asStateFlow()

    /** The machine that owns [sessionId]; never-seen ids are the PC's (an unknown session then 404s as before). */
    fun machineOf(sessionId: String): CBoxMachine =
        synchronized(routes) { routes[sessionId] }?.takeIf { it in clients } ?: CBoxMachine.Pc

    /** laptop has at least one chat: only then does the sessions screen tag rows with their machine. */
    val laptopInUse: Boolean get() = synchronized(routes) { routes.values.any { it == CBoxMachine.Laptop } }

    /** The row tag for [s], or null when tags are off (laptop unused, so the old look stays). */
    fun tag(s: CBoxSession): String? = if (laptopInUse) machineOf(s.id).label else null

    /**
     * PC ids are not stored (the default). Non-PC ids are touched (moved to the newest end, LRU) so a chat still in
     * use is never the one the cap drops. A change of the set or its order is persisted at once.
     */
    private fun record(ids: Collection<String>, machine: CBoxMachine) = synchronized(routes) {
        if (ids.isEmpty()) return@synchronized
        val before = routes.entries.map { it.key to it.value }
        if (machine == CBoxMachine.Pc) ids.forEach { routes.remove(it) }
        else ids.forEach { routes.remove(it); routes[it] = machine }
        // Capped so the prefs entry can't grow forever (the least recently used ids then fall back to the PC).
        while (routes.size > MAX_ROUTES) routes.remove(routes.keys.first())
        if (routes.entries.map { it.key to it.value } != before) prefs.setRoutes(routes.mapValues { it.value.id })
    }

    /** Per-session calls touch a non-PC id in memory (LRU; persisted with the next change). */
    private fun on(id: String): CBoxService {
        val m = synchronized(routes) { routes.remove(id)?.also { routes[id] = it } }?.takeIf { it in clients } ?: CBoxMachine.Pc
        return clients.getValue(m)
    }

    // ---- reachability (fix1): lists and streams keep [reach] current, not only the new-chat sheet's health check ----

    /** [m] answered: Up, keeping the features a health check already read (a bare Up has none: unknown). */
    private fun markUp(m: CBoxMachine) = _reach.update { it + (m to (it[m] as? CBoxReach.Up ?: CBoxReach.Up(CBoxHealth()))) }
    private fun markDown(m: CBoxMachine) = _reach.update { if (it[m] is CBoxReach.Down) it else it + (m to CBoxReach.Down("offline")) }

    /**
     * The machines the sessions screen calls offline: the PC when down, laptop only while it has chats (an unused
     * laptop being off is nobody's business, so the old look stays).
     */
    fun offline(reach: Map<CBoxMachine, CBoxReach> = _reach.value): List<CBoxMachine> =
        machines.filter { m -> reach[m] is CBoxReach.Down && (m == CBoxMachine.Pc || laptopInUse) }

    /**
     * Whether [sessionId]'s machine has [feature] (`computer`, `term`, ...). PC chats keep the PC-only actions the
     * booted side of pc serves (1.17.0: Arch has `computer`, no `term`; unknown = yes, as before); other machines
     * need it in their health `features` (unknown = no: laptop is cbox-only).
     */
    fun supports(sessionId: String, feature: String): Boolean {
        val m = machineOf(sessionId)
        if (m == CBoxMachine.Pc) return com.ikohub.PcHost.side.value?.has(feature) ?: true
        return (_reach.value[m] as? CBoxReach.Up)?.health?.features?.contains(feature) ?: false
    }

    /** Refreshes both machines' reachability (the new-chat sheet calls it when it opens). */
    suspend fun checkReach() = coroutineScope {
        clients.keys.map { m ->
            async {
                val r = try {
                    CBoxReach.of(withTimeout(laptopTimeoutMs) { health(m) })
                } catch (e: CancellationException) {
                    if (e is TimeoutCancellationException) CBoxReach.Down("offline") else throw e
                } catch (e: Exception) {
                    CBoxReach.of(e)
                }
                _reach.update { it + (m to r) }
            }
        }.forEach { it.await() }
        fallBack()
    }

    // ---- lists ----

    /** The running laptop list call per `archived` (refreshes share it, so a hanging laptop costs one call). */
    private val laptopCalls = HashMap<Boolean, Deferred<Result<CBoxSessionList>>>()
    /**
     * Set when a background laptop call first finds its chats; [events] consumes it once and passes
     * [CBoxStreamItem.refetch] so the model refetches. A flag, not an event: found while nobody collects the events
     * (app in the background), it is replayed to the next collector.
     */
    private val laptopFound = MutableStateFlow(false)
    /** Bumped by each create on laptop; a list call notes it at its start (a call that started earlier can't know the chat). */
    private val createSeq = AtomicLong()
    /** Chats created on laptop by id, with the [createSeq] of their create, until a list started after it answers. */
    private val created = ConcurrentHashMap<String, Pair<Long, CBoxSession>>()

    /** [l] (an unarchived laptop list from a call started at [since]) plus the chats created after that start. */
    private fun withCreatedSince(l: CBoxSessionList, since: Long): CBoxSessionList {
        created.entries.removeIf { it.value.first <= since }
        val ids = l.sessions.mapTo(HashSet()) { it.id }
        val newer = created.values.sortedBy { it.first }.map { it.second }.filter { it.id !in ids }
        return if (newer.isEmpty()) l else l.copy(sessions = l.sessions + newer)
    }

    /**
     * laptop's list in [background], capped at [laptopTimeoutMs]; its outcome updates reach, its last rows and the
     * routes whether or not anyone still waits for it. Never fails (only a cancelled [background] cancels it).
     */
    private fun laptopCall(c: CBoxService, archived: Boolean): Deferred<Result<CBoxSessionList>> = synchronized(laptopCalls) {
        laptopCalls[archived]?.takeIf { it.isActive }?.let { return it }
        val since = createSeq.get()
        val d = background.async {
            val raw = try {
                Result.success(withTimeout(laptopTimeoutMs) { c.sessions(archived) })
            } catch (e: CancellationException) {
                if (e !is TimeoutCancellationException) throw e
                Result.failure(e)
            } catch (e: Exception) {
                Result.failure(e)
            }
            // A list that started before a create on laptop lacks that chat: keep it (keepCreated's row).
            val r = if (archived) raw else raw.map { withCreatedSince(it, since) }
            r.onSuccess { l ->
                val wasInUse = laptopInUse
                markUp(CBoxMachine.Laptop)
                lastLists[CBoxMachine.Laptop to archived] = l
                if (!archived) _laptopList.value = l
                record(l.sessions.map { it.id }, CBoxMachine.Laptop)
                if (!wasInUse && laptopInUse) laptopFound.value = true
            }.onFailure { markDown(CBoxMachine.Laptop) }
            r
        }
        laptopCalls[archived] = d
        d.invokeOnCompletion { synchronized(laptopCalls) { if (laptopCalls[archived] === d) laptopCalls.remove(archived) } }
        d
    }

    /** A chat created on laptop joins its last rows, so a failed list before the next good one doesn't drop it. */
    private fun keepCreated(machine: CBoxMachine, s: CBoxSession) {
        if (machine == CBoxMachine.Pc) return
        created[s.id] = createSeq.incrementAndGet() to s
        lastLists.compute(machine to false) { _, l ->
            val base = l ?: CBoxSessionList(emptyList())
            base.copy(sessions = base.sessions.filter { it.id != s.id } + s)
        }
    }

    /**
     * Both machines in parallel; the PC's list never waits on laptop for long. The PC's list is used as it comes
     * (its folders, cap, clock, viewer); laptop's phone chats are added (never its computer sessions).
     * - laptop unused (no chats known): the PC's list returns as soon as it answers; laptop's call goes on in the
     *   background (its reach for the picker; found chats trigger a refetch) and is merged only if already done.
     * - laptop in use: after the PC answered, at most [laptopGraceMs] more; then its last rows, marked offline.
     * The PC failing throws as before, unless laptop has chats and answers (then the PC's last rows stay).
     */
    override suspend fun sessions(archived: Boolean): CBoxSessionList {
        val lap = clients[CBoxMachine.Laptop]?.let { laptopCall(it, archived) }
        val pcResult = runCatching { pc.sessions(archived) }.onFailure { if (it is CancellationException) throw it }
        pcResult.exceptionOrNull().let { e ->
            if (e == null || e is CBoxHttpException && e.isRegistryBlocked) markUp(CBoxMachine.Pc) else markDown(CBoxMachine.Pc)
        }
        val pcFailed = pcResult.exceptionOrNull()
        val blocked = pcFailed is CBoxHttpException && pcFailed.isRegistryBlocked
        val lapResult: Result<CBoxSessionList>? = when {
            lap == null -> null
            lap.isCompleted -> lap.await()
            !laptopInUse || blocked -> null
            // No PC list to hold up: laptop's own answer decides (bounded by its timeout).
            pcFailed != null -> lap.await()
            else -> withTimeoutOrNull(laptopGraceMs) { lap.await() } ?: run { markDown(CBoxMachine.Laptop); null }
        }
        val lapList = lapResult?.getOrNull() ?: lastLists[CBoxMachine.Laptop to archived]
        val pcList = pcResult.getOrNull()?.also { l ->
            lastLists[CBoxMachine.Pc to archived] = l
            record(l.sessions.map { it.id }, CBoxMachine.Pc)
        } ?: run {
            val e = pcFailed!!
            if (blocked || lapResult?.isSuccess != true || !laptopInUse) throw e
            lastLists[CBoxMachine.Pc to archived] ?: CBoxSessionList(emptyList())
        }
        return mergeCBoxLists(pcList, lapList)
    }

    // ---- per-session calls: the owner machine ----

    override suspend fun session(id: String, before: Int?, limit: Int?) = on(id).session(id, before, limit)
    override suspend fun create(cwd: String, model: String?, effort: String?, text: String?, clientId: String?): CBoxReply {
        val machine = _picked.value
        val r = clients.getValue(machine).create(cwd, model, effort, text, clientId)
        record(listOf(r.session.id), machine)
        keepCreated(machine, r.session)
        wake(machine)
        return r
    }
    override suspend fun patch(id: String, title: String?, archived: Boolean?) = on(id).patch(id, title, archived)
    override suspend fun send(id: String, text: String, clientId: String?, attachmentIds: List<String>) =
        on(id).send(id, text, clientId, attachmentIds)
    override suspend fun interrupt(id: String) = on(id).interrupt(id)
    override suspend fun keys(id: String, keys: List<String>) = on(id).keys(id, keys)
    override suspend fun screenKeys(id: String, keys: List<String>, cardRev: Long?) = on(id).screenKeys(id, keys, cardRev)
    override suspend fun choose(id: String, revision: Long, optionId: String) = on(id).choose(id, revision, optionId)
    override suspend fun show(id: String) = on(id).show(id)
    override suspend fun close(id: String) = on(id).close(id)
    override suspend fun resume(id: String) = on(id).resume(id)
    override suspend fun end(id: String) = on(id).end(id)
    override suspend fun commands(id: String, fresh: Boolean) = on(id).commands(id, fresh)
    override suspend fun tool(id: String, toolId: String) = on(id).tool(id, toolId)
    /** "Open on PC" is the PC's viewer only. */
    override suspend fun viewerAvailable() = pc.viewerAvailable()
    /** 1.10.1: the status line's numbers come from the PC (its Claude profiles hold the account's readings). */
    override suspend fun usage() = pc.usage()

    // ---- events ----

    /**
     * Both streams as one. The PC's stream drives it as before (`connected`, ending or failing ends this flow), except
     * while laptop has chats and its stream is up: then a PC drop is retried here and laptop's events keep coming.
     * laptop's stream never fails the flow (retried every [laptopRetryMs]); its `connected` is passed on (so the
     * model refetches) only while laptop has chats. Event ids become [CBoxCursor] cursors.
     */
    override fun events(after: String?): Flow<CBoxStreamItem> = channelFlow {
        // Left screen / dropped flow: no stream is connected any more.
        coroutineContext[Job]?.invokeOnCompletion { streaming.clear() }
        val (pcAfter, lapAfter) = CBoxCursor.split(after)
        val pcLast = AtomicReference(pcAfter)
        val lapLast = AtomicReference(lapAfter)
        val lapUp = AtomicBoolean(false)
        clients[CBoxMachine.Laptop]?.let { lapClient ->
            launch {
                while (true) {
                    try {
                        lapClient.events(lapLast.get()).collect { item ->
                            if (item.event == null) {
                                lapUp.set(true)
                                connected(CBoxMachine.Laptop)
                                markUp(CBoxMachine.Laptop)
                                if (laptopInUse) send(item)
                                return@collect
                            }
                            item.id?.let { lapLast.set(it) }
                            send(item.copy(id = item.id?.let { CBoxCursor.join(pcLast.get(), it) }))
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        markDown(CBoxMachine.Laptop)
                    }
                    lapUp.set(false)
                    streaming -= CBoxMachine.Laptop
                    retryWait(CBoxMachine.Laptop, laptopRetryMs)
                }
            }
        }
        // A background list call found laptop's chats: refetch only (not a connect: the link's state is the streams').
        launch { laptopFound.collect { if (it && laptopFound.compareAndSet(true, false)) send(CBoxStreamItem.refetch) } }
        var backoff = 1_000L
        while (true) {
            val failure = try {
                pc.events(pcLast.get()).collect { item ->
                    if (item.event == null) { backoff = 1_000L; connected(CBoxMachine.Pc); markUp(CBoxMachine.Pc) }
                    item.id?.let { pcLast.set(it) }
                    send(if (item.id == null) item else item.copy(id = CBoxCursor.join(item.id, lapLast.get())))
                }
                null
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                markDown(CBoxMachine.Pc)
                e
            }
            streaming -= CBoxMachine.Pc
            // The PC dropped: while laptop has chats, give its stream a moment to come up before deciding.
            if (laptopInUse && clients.containsKey(CBoxMachine.Laptop)) {
                var waited = 0L
                while (!lapUp.get() && waited < laptopTimeoutMs) { delay(200); waited += 200 }
            }
            if (!(lapUp.get() && laptopInUse)) {
                coroutineContext.cancelChildren()
                if (failure != null) throw failure
                return@channelFlow
            }
            retryWait(CBoxMachine.Pc, backoff)
            backoff = (backoff * 2).coerceAtMost(15_000L)
        }
    }

    companion object {
        const val LAPTOP_TIMEOUT_MS = 8_000L
        const val MAX_ROUTES = 500
        const val LAPTOP_GRACE_MS = 1_000L

        /** The app's router: the PC's client as before, plus laptop's (same token, [CBoxMachine.Laptop]'s URL). */
        fun of(config: HubConfig, prefs: CBoxMachinePrefs, laptopUrl: String = BuildConfig.CBOX_LAPTOP_URL): CBoxRouter {
            val configs = CBoxMachine.entries.associateWith { cboxMachineConfig(config, it, laptopUrl) }
            return CBoxRouter(configs.mapValues { (_, c) -> CBoxHttp(c) }, prefs, health = { m -> fetchHealth(configs.getValue(m)) })
        }

        suspend fun fetchHealth(config: HubConfig): CBoxHealth = withContext(Dispatchers.IO) {
            val call = HubApi.client.newCall(HubApi(config).pc("health").build())
            call.execute().use { r ->
                val body = r.bodyOrThrow().string()
                if (!r.isSuccessful) throw CBoxHttpException(r.code, cboxErrorCode(body.take(4096)), CBoxHttp.errorText(r.code, body.take(4096)))
                CBoxHealth.parse(body)
            }
        }
    }
}

/**
 * The PC's list with laptop's phone chats added ([laptop] null = PC only, returned as is). Folders, cap, clock,
 * viewer and `computer_send` stay the PC's; an id on both (can't happen with UUIDs) keeps the PC's row.
 */
internal fun mergeCBoxLists(pc: CBoxSessionList, laptop: CBoxSessionList?): CBoxSessionList {
    if (laptop == null || laptop.sessions.isEmpty()) return pc
    val ids = pc.sessions.mapTo(HashSet()) { it.id }
    val extra = laptop.sessions.filter { !it.isComputer && it.id !in ids }
    return if (extra.isEmpty()) pc else pc.copy(sessions = pc.sessions + extra)
}

/** The new-chat sheet's folders for [machine]: the PC's from the store, laptop's from its own list. */
internal fun cboxSheetCwds(router: CBoxRouter?, machine: CBoxMachine, store: CBoxStore): List<String> =
    if (router == null || machine == CBoxMachine.Pc) store.cwds else router.laptopList.value?.cwds.orEmpty()

/** [machine]'s live-chat cap: the PC's from the store, laptop's from its own list (6 until it answered). */
internal fun cboxLiveLimitOn(router: CBoxRouter?, machine: CBoxMachine, store: CBoxStore): Int =
    if (router == null || machine == CBoxMachine.Pc) store.liveLimit else router.laptopList.value?.liveLimit ?: 6

/** Live-cap check for a new chat on [machine]: that machine's live phone chats against its own cap. */
internal fun cboxCanCreateOn(router: CBoxRouter?, machine: CBoxMachine, store: CBoxStore): Boolean {
    if (router == null || !router.laptopInUse && machine == CBoxMachine.Pc) return store.canCreate
    val limit = cboxLiveLimitOn(router, machine, store)
    val live = store.sessions.values.count { it.state.isLive && !it.isComputer && router.machineOf(it.id) == machine }
    return live < limit
}

/** The sessions screen's muted note for a machine that can't be reached. */
internal fun cboxOfflineNote(m: CBoxMachine): String = "${m.label} offline"

/** "Show on PC" (the WezTerm viewer on pc) only for a chat whose machine has the PC's computer features. */
internal fun cboxCanShowOnPc(router: CBoxRouter?, sessionId: String): Boolean = router?.supports(sessionId, "computer") ?: true

/** The raw screen is pc-agent's `/api/term/ws`: only on a machine with the `term` feature (never laptop's agent). */
internal fun cboxHasRawScreen(router: CBoxRouter?, sessionId: String): Boolean = router?.supports(sessionId, "term") ?: true

/** The open chat's machine is down (the chat screen then shows "offline" even while the other machine's stream is up). */
internal fun cboxMachineDown(router: CBoxRouter?, reach: Map<CBoxMachine, CBoxReach>?, sessionId: String?): Boolean =
    router != null && reach != null && sessionId != null && router.machineOf(sessionId) in router.offline(reach)

/** Start needs the picked machine reachable (Unknown counts: the create then answers for itself). */
internal fun cboxStartEnabled(router: CBoxRouter?, machine: CBoxMachine, reach: Map<CBoxMachine, CBoxReach>?): Boolean =
    router == null || reach?.get(machine)?.usable ?: true
