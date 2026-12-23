package com.ikohub.machines

import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.ikohub.HubConfig
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch

@Immutable internal data class Sample(val t: Long, val v: Float)

/** Everything the tab knows, replaced as a whole when an answer arrives. */
@Immutable internal data class Snapshot(
    /** laptop and pi (and whatever else hub-api reports); null until its first answer or failure. */
    val servers: List<Machine>? = null,
    val pc: Machine? = null,
    /** hub-api itself gave nothing: every server's numbers are old, whatever state they are in. */
    val serversLost: Trouble? = null,
    /** Per machine, per meter key (or "rx"/"tx"): the samples of the last minutes, oldest first. */
    val history: Map<String, Map<String, List<Sample>>> = emptyMap(),
    val now: Long = 0,
    /** When the servers were last asked and had answered or failed; older = the tab was just opened again. */
    val polledAt: Long = 0,
)

/**
 * The machines as last seen, kept for the life of the app so that opening the tab again shows them at once. The two
 * sources land on their own: a sleeping PC, which only times out, never holds the servers' numbers back.
 */
internal class MachinesStore(private val clock: () -> Long = { System.currentTimeMillis() / 1000 }) {
    var snapshot by mutableStateOf(Snapshot())
        private set
    private var pcUrl: String? = null

    suspend fun refresh(api: MachinesApi) = coroutineScope {
        snapshot = snapshot.copy(now = clock())
        launch { onServers(api.servers()) }
        launch { onPc(api.pc(), api.pcUrl) }
        Unit
    }

    fun onServers(answer: Result<List<Machine>>) {
        val now = clock()
        val old = snapshot.servers.orEmpty().associateBy(Machine::id)
        val trouble = answer.exceptionOrNull()?.let(::troubleOf)
        val rows = answer.getOrNull().orEmpty().filter { it.id != "pc" }
        val ids = ServerIds + (rows.map(Machine::id) + old.keys).filter { it !in ServerIds }.distinct()
        val next = ids.map { id -> settle(old[id], rows.firstOrNull { it.id == id } ?: offline(id, trouble ?: Trouble.Silent), now) }
        snapshot = snapshot.copy(servers = next, serversLost = trouble?.takeIf { next.none(Machine::online) }, now = now, polledAt = now,
            history = rows.filter(Machine::online).fold(snapshot.history) { all, m -> record(all, m, now) })
    }

    fun onPc(answer: Machine, url: String) {
        val now = clock()
        // The other OS is booted: the numbers of the one before say nothing about it.
        val same = pcUrl == null || pcUrl == url
        pcUrl = url
        val history = if (same) snapshot.history else snapshot.history - "pc"
        snapshot = snapshot.copy(pc = settle(snapshot.pc.takeIf { same }, answer, now), now = now, history = record(history, answer, now))
    }

    private fun record(all: Map<String, Map<String, List<Sample>>>, machine: Machine, now: Long): Map<String, Map<String, List<Sample>>> {
        val stats = machine.stats?.takeIf { machine.online } ?: return all
        val values = meters(stats).associate { it.key to it.share } +
            listOfNotNull(stats.network?.rxBps?.let { "rx" to it.toFloat() }, stats.network?.txBps?.let { "tx" to it.toFloat() })
        val before = all[machine.id].orEmpty()
        return all + (machine.id to values.mapValues { (key, v) ->
            before[key].orEmpty().filter { it.t > now - HistoryS && it.t < now } + Sample(now, v)
        })
    }

    companion object {
        /** How far back a sparkline goes. */
        const val HistoryS = 300L

        private var current: Pair<String, MachinesStore>? = null

        /** One store per set of servers; a change of the booted OS keeps it. Main thread only. */
        fun of(config: HubConfig): MachinesStore {
            val key = listOf(config.hub, config.pcWindows, config.pcArch).joinToString("|")
            current?.takeIf { it.first == key }?.let { return it.second }
            return MachinesStore().also { current = key to it }
        }
    }
}
