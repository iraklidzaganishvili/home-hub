package com.ikohub.machines

import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.ikohub.HttpStatusException
import com.ikohub.HubApi
import com.ikohub.HubConfig
import com.ikohub.attempt
import com.ikohub.bodyOrThrow
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject

/** The updates routes of one agent; every call names the base it asks ([updatesBase]). */
internal class UpdatesApi(config: HubConfig) {
    private val api = HubApi(config)

    companion object {
        private fun client(seconds: Long): OkHttpClient = HubApi.client.newBuilder().connectTimeout(3_500, TimeUnit.MILLISECONDS)
            .readTimeout(seconds, TimeUnit.SECONDS).callTimeout(seconds, TimeUnit.SECONDS).build()
        private val quick by lazy { client(10) }
        private val start by lazy { client(20) }
        /** A look for updates goes out to the mirrors: the agent gives it 90 s. */
        private val slow by lazy { client(100) }
        private val json = "application/json".toMediaType()
    }

    fun statusRequest(base: String): Request = api.request(base, "api", "updates").build()
    fun checkRequest(base: String): Request = api.request(base, "api", "updates", "check").post("{}".toRequestBody(json)).build()
    fun installRequest(base: String, restart: Boolean): Request =
        api.request(base, "api", "updates", "install").post(JSONObject().put("restart", restart).toString().toRequestBody(json)).build()

    private suspend fun ask(request: Request, client: OkHttpClient): UpdateStatus {
        val raw = api.execute(request, client) { it.bodyOrThrow().string() }
        return withContext(Dispatchers.Default) { parseUpdates(raw) }
    }

    suspend fun status(base: String): UpdateStatus = ask(statusRequest(base), quick)
    suspend fun check(base: String): UpdateStatus = ask(checkRequest(base), slow)
    suspend fun install(base: String, restart: Boolean) { api.execute(installRequest(base, restart), start) { it.bodyOrThrow().string() } }
}

/** The button was pressed and the machine has not shown the run yet. [before]: the run it showed then. [sure]: it said yes. */
@Immutable internal data class Pressed(val at: Long, val restart: Boolean, val before: Long?, val sure: Boolean = false)

internal enum class Going { No, Starting, Running, Restarting, NotBack }

/** What one machine said last, and what the app knows on top of it. Times by the phone's clock. */
@Immutable internal data class MachineUpdates(
    val status: UpdateStatus? = null,
    val seenAt: Long? = null,
    /** Why the last ask got nothing; null = it answered, or was never asked. */
    val trouble: Trouble? = null,
    /** The first ask without an answer since the last one with. */
    val silentSince: Long? = null,
    val pressed: Pressed? = null,
    /** Since when it is restarting, as far as the app can tell. */
    val restartAt: Long? = null,
    val checking: Boolean = false,
    val message: String? = null,
) {
    /** One missed answer is no silence yet. */
    fun silent(now: Long) = silentSince != null && now - silentSince >= GraceS

    private val restarts get() = status?.run?.let { it.state == RunState.Restarting || (it.state == RunState.Running && it.restart) } == true ||
        pressed?.let { it.sure && it.restart } == true

    fun going(now: Long): Going {
        val run = status?.run
        fun restart() = if (now - (restartAt ?: now) < RestartWaitS) Going.Restarting else Going.NotBack
        return when {
            run?.state == RunState.Restarting -> restart()
            silent(now) && restarts -> restart()
            run?.state == RunState.Running -> Going.Running
            pressed != null && !silent(now) -> Going.Starting
            else -> Going.No
        }
    }

    fun answered(s: UpdateStatus, now: Long): MachineUpdates {
        val p = pressed
        val began = p != null && s.run != null && s.run.startedAt != p.before
        // A bare restart may leave no run behind: it is over when the machine was away, or no longer waits for one.
        val restarted = p != null && p.restart && ((p.sure && silent(now)) || (status?.restartPending == true && !s.restartPending))
        val never = p != null && !began && !restarted && now - p.at > StartWaitS
        return copy(status = s, seenAt = now, trouble = null, silentSince = null,
            pressed = p.takeIf { !began && !restarted && !never },
            message = when { never -> "It didn't start. You can try again."; began || restarted -> null; else -> message },
            restartAt = if (s.run?.state == RunState.Restarting) restartAt ?: now else null)
    }

    fun unanswered(why: Trouble, now: Long) =
        copy(trouble = why, silentSince = silentSince ?: now, restartAt = restartAt ?: now.takeIf { restarts })

    companion object {
        /** A restart that takes longer than this went wrong. */
        const val RestartWaitS = 600L
        /** An install that was asked for shows up within this, or never started. */
        const val StartWaitS = 60L
    }
}

@Immutable internal data class UpdatesSnapshot(val machines: Map<String, MachineUpdates> = emptyMap(), val now: Long = 0) {
    fun of(id: String) = machines[id] ?: MachineUpdates()
}

/** The updates of each machine as last heard, kept for the life of the app. Main thread only. */
internal class UpdatesStore(private val clock: () -> Long = { System.currentTimeMillis() / 1000 }) {
    var snapshot by mutableStateOf(UpdatesSnapshot())
        private set
    private var turns = 0L
    private val landed = mutableMapOf<String, Long>()

    private fun edit(id: String, change: (MachineUpdates) -> MachineUpdates) {
        snapshot = UpdatesSnapshot(snapshot.machines + (id to change(snapshot.of(id))), clock())
    }

    fun land(id: String, answer: Result<UpdateStatus>) = edit(id) { m ->
        answer.fold({ m.answered(it, clock()) }, { m.unanswered(troubleOf(it), clock()) })
    }

    /** Asks once; true = it answered. An answer older than one already shown is dropped. */
    suspend fun refresh(id: String, ask: suspend () -> UpdateStatus): Boolean {
        val turn = ++turns
        val answer = attempt { ask() }
        if (turn > (landed[id] ?: 0)) { landed[id] = turn; land(id, answer) }
        return answer.isSuccess
    }

    /** True while something goes on that is worth asking for every few seconds. */
    fun busy(id: String) = snapshot.of(id).going(snapshot.now).let { it != Going.No && it != Going.NotBack }

    suspend fun check(id: String, ask: suspend () -> UpdateStatus) {
        if (snapshot.of(id).checking) return
        edit(id) { it.copy(checking = true, message = null) }
        try {
            attempt { ask() }.fold({ landed[id] = ++turns; land(id, Result.success(it)) },
                { e -> edit(id) { it.copy(message = if (e is HttpStatusException) e.message else "Couldn't check for updates. Try again.") } })
        } finally {
            edit(id) { it.copy(checking = false) }
        }
    }

    /** [send] asks the machine to install; it is sent once, never repeated. What follows shows in the next answers. */
    suspend fun install(id: String, restart: Boolean, send: suspend (Boolean) -> Unit) {
        val m = snapshot.of(id)
        if (m.going(clock()) != Going.No) return
        edit(id) { it.copy(pressed = Pressed(clock(), restart, it.status?.run?.startedAt), message = null) }
        attempt { send(restart) }.fold(
            { edit(id) { it.copy(pressed = it.pressed?.copy(sure = true)) } },
            { e ->
                edit(id) {
                    // Lost on the way: it may have started all the same, so nothing can be pressed until it says.
                    if (e is IOException && e !is HttpStatusException) it.copy(message = "It didn't answer, so it isn't sure yet that this started.")
                    else it.copy(pressed = null, message = e.message ?: "That didn't work.")
                }
            })
    }

    companion object {
        /** Outlives the tab: leaving it must not cut off a look for updates or an install on its way out. */
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

        private var current: Pair<String, UpdatesStore>? = null

        fun of(config: HubConfig): UpdatesStore {
            val key = listOf(config.laptop, config.pcWindows, config.pcArch, config.token).joinToString("|")
            current?.takeIf { it.first == key }?.let { return it.second }
            return UpdatesStore().also { current = key to it }
        }
    }
}
