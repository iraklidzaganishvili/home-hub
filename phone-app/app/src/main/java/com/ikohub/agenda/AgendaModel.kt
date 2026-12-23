package com.ikohub.agenda

import android.content.Context
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.ikohub.HttpStatusException
import com.ikohub.HubConfig
import com.ikohub.attempt
import com.ikohub.ui.HubRefreshGate
import java.io.IOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.UnknownHostException
import java.time.LocalDate
import java.time.ZoneId
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

private const val MINUTE_MS = 60_000L
/** The saved list says nothing about its age until it is this old, nor a change about waiting. */
private const val OLD_MS = 10 * MINUTE_MS
private const val STALE_MS = 15 * MINUTE_MS
/** How long a ticked row stays, so the user sees which one he ticked. */
internal const val TICK_HOLD_MS = 900L
/** The server gives the calendar 25 s, and a sync may be ahead of this. */
private const val ADD_MS = 45_000L

/** "Done · Waive NUSHP health plan", for a few seconds, with the way back if there is one. */
internal class AgendaBar(val said: String, val title: String, val undo: (() -> Unit)?)

/**
 * The Agenda tab's taps and what it shows. The list itself lives in [AgendaStore]; a tap is saved there first and sent
 * after, in its own scope, so leaving the tab never costs one.
 */
@Stable
internal class AgendaModel(context: Context, private val config: HubConfig, private val server: AgendaServer = AgendaApi(config),
    val now: () -> Long = System::currentTimeMillis, val zone: () -> ZoneId = ZoneId::systemDefault,
    private val declineMs: Long = DECLINE_HOLD_MS) {
    private val context = context.applicationContext
    private val store = Agenda.store(this.context)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** Ids shown ticked where they stand, for a moment after the tap. */
    private val held = MutableStateFlow<Set<String>>(emptySet())
    private val asking = MutableStateFlow<Map<Long, OfferTry>>(emptyMap())
    private val showDone = MutableStateFlow(false)
    /** Why the last sync brought no list, and whether the user asked for that sync. */
    private data class Trouble(val text: String, val asked: Boolean)
    private val trouble = MutableStateFlow<Trouble?>(null)
    /** The day shown instead of the normal list. */
    private val day = MutableStateFlow<LocalDate?>(null)
    /** What the store does not know: see [held], [asking] and [day]. */
    private data class Taps(val held: Set<String> = emptySet(), val asking: Map<Long, OfferTry> = emptyMap(), val day: LocalDate? = null)

    var page by mutableStateOf(firstPage())
        private set
    private fun firstPage() = store.state.value?.let { pageOf(it, Taps(day = day.value), false, null, now()) }
    /** What the detail shows: straight from the store, never a moment behind it. */
    val state get() = store.state
    var bar by mutableStateOf<AgendaBar?>(null)
    /** A tap the phone could not save, in a sentence. What the calendar refused is in [AgendaState.refused]. */
    var failed by mutableStateOf<String?>(null)
    val gate = HubRefreshGate { sync() }

    /** Keeps [page] up to date with the store, the taps and the clock. Runs while the tab is in front. */
    suspend fun watch() {
        // Read through settle, never store.read(): beside a running settle that could bring back the copy from before a tap.
        if (store.state.value == null) scope.launch { attempt { Agenda.settle(context) } }
        val minutes = flow { while (true) { emit(now()); delay(MINUTE_MS - now().mod(MINUTE_MS)) } }
        combine(store.state.filterNotNull(), combine(held, asking, day, ::Taps), showDone, trouble, minutes, ::pageOf).flowOn(Dispatchers.Default).collect { page = it }
    }

    private fun pageOf(state: AgendaState, taps: Taps, showDone: Boolean, trouble: Trouble?, now: Long): AgendaPage {
        val held = taps.held
        val zone = zone()
        val items = state.items.map { if (it.id in held) it.copy(done = false) else it }
        val notice = notice(state, trouble, now, zone)
        val waiting = state.items.isEmpty() && !state.synced
        val marks = agendaMarks(state.items, now, zone, state.syncedAt.takeIf { it > 0 } ?: now)
        taps.day?.takeIf { it != marks.today }?.let { day ->
            val of = dayItems(items, day, zone)
            return AgendaPage(marks.today, dateText(day), dayLine(of.map { if (it.id in held) it.copy(done = true) else it }, now, zone),
                dayRows(of, day, now, zone, held), notice, waiting, marks, day)
        }
        val view = agendaView(items, now, zone)
        val still = if (held.isEmpty()) view else view.copy(todo = view.todo.filterNot { it.id in held })
        return AgendaPage(view.now, dateText(view.now), headerLine(still, now, zone), agendaRows(view, now, zone, held, showDone, state.offered, taps.asking),
            notice, waiting, marks)
    }

    private fun notice(state: AgendaState, trouble: Trouble?, now: Long, zone: ZoneId): String? {
        val last = state.lastSync?.takeIf { it > 0 }
        fun moment(ms: Long) = clockText(clockOf(ms, zone)).let { if (dayOf(ms, zone) == dayOf(now, zone)) it else "${dateText(dayOf(ms, zone))}, $it" }
        val old = when {
            last == null -> trouble?.text
            trouble != null && (trouble.asked || now - last > OLD_MS) -> "${trouble.text} This is the list from ${moment(last)}."
            // The server answers, but the calendar behind it does not.
            state.syncedAt > 0 && now - state.syncedAt > STALE_MS -> "The calendar has not answered since ${moment(state.syncedAt)}. Changes since then may be missing."
            else -> null
        }
        val waiting = state.unsent.count { now - it.at > OLD_MS } + state.declined.count { it.sentAt == null && now - it.sendAt > OLD_MS }
        val unsent = if (waiting == 0) null else "${if (waiting == 1) "1 change is" else "$waiting changes are"} saved here but not sent yet."
        return listOfNotNull(old, unsent).joinToString(" ").ifEmpty { null }
    }

    // ---------------------------------------------------------------- the server

    private suspend fun sync() {
        val before = store.state.value?.lastSync
        val failure = attempt { Agenda.sync(context, config, server) }.exceptionOrNull()
        // A sync also fails when only a change could not be sent; the list came all the same then.
        val came = store.state.value?.lastSync != before
        trouble.value = if (came) null else Trouble(if (failure is HttpStatusException) failure.message.orEmpty() else "Can't reach the calendar.", asked = gate.refreshing)
    }

    private val sending = Mutex()
    private val queued = AtomicBoolean()

    /** Many taps in a row need one more sync, not one each. */
    private suspend fun send() {
        if (!queued.getAndSet(true)) sending.withLock { queued.set(false); gate.reloadFresh() }
    }

    // ---------------------------------------------------------------- taps

    private class Tap(val value: Long)
    private val order = Mutex()
    /** Ticks by uid whose save is still under way: the next tap goes by these, the store does not know them yet. */
    private val ticking = ConcurrentHashMap<String, Tap>()

    /** Saves the change, then sends it. The job ends when it is saved. UNDISPATCHED: two quick taps are saved in their order. */
    private fun change(item: AgendaItem, change: AgendaChange, value: Long): Job {
        val tap = Tap(value)
        if (change == AgendaChange.Done) ticking[item.uid] = tap
        val saved = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            order.withLock {
                attempt { Agenda.edit(context, item.uid, change, value) }
                    .onFailure { failed = unsaved(item.title) }
                // Only this tap's own mark: a later tap has put its own there.
                ticking.remove(item.uid, tap)
            }
        }
        scope.launch { saved.join(); send() }
        return saved
    }

    private fun unsaved(title: String) = "The phone could not save the change to \"$title\". Its storage may be full."

    /** the user has read what the calendar refused. */
    fun seen(said: List<String>) { scope.launch { attempt { Agenda.settle(context) { it.copy(refused = it.refused - said.toSet()) } } } }

    private fun item(id: String) = store.state.value?.items?.find { it.id == id }

    /** The round target: ticks, or takes the tick back. A repeating item has none (the server refuses it). */
    fun tick(id: String) {
        val item = item(id)?.takeUnless { it.recurring } ?: return
        if (id in held.value) { untick(item); return }
        if (ticking[item.uid]?.let { it.value != 0L } ?: item.done) {
            change(item, AgendaChange.Done, 0)
            bar = AgendaBar("Back on the list", item.title) { change(item, AgendaChange.Done, 1); bar = null }
            return
        }
        held.update { it + id }
        val saved = change(item, AgendaChange.Done, 1)
        bar = AgendaBar("Done", item.title) { untick(item) }
        scope.launch { delay(TICK_HOLD_MS); saved.join(); held.update { it - id } }
    }

    private fun untick(item: AgendaItem) {
        change(item, AgendaChange.Done, 0)
        held.update { it - item.id }
        bar = null
    }

    fun move(item: AgendaItem, start: Long) {
        if (item.recurring || start == item.start) return
        change(item, AgendaChange.Move, start)
        val today = dayOf(now(), zone())
        val word = dayWord(dayOf(start, zone()), today).let { if (item.allDay) it else "$it, ${clockText(clockOf(start, zone()))}" }
        bar = AgendaBar("Moved to $word", item.title) { change(item, AgendaChange.Move, item.start); bar = null }
    }

    /** From a row, which knows the item only by its id. */
    fun move(id: String, start: Long) { item(id)?.let { move(it, start) } }
    fun drop(id: String) { item(id)?.let(::drop) }

    fun drop(item: AgendaItem) {
        if (item.recurring) return
        change(item, AgendaChange.Drop, 1)
        bar = AgendaBar("Dropped", item.title) { change(item, AgendaChange.Drop, 0); bar = null }
    }

    /** Undoes a drop from the detail. */
    fun restore(item: AgendaItem) {
        change(item, AgendaChange.Drop, 0)
        bar = AgendaBar("Back on the list", item.title) { change(item, AgendaChange.Drop, 1); bar = null }
    }

    fun toggleDone() = showDone.update { !it }

    /** Shows [on] alone, null the normal list. [atOnce]: [page] is there before this returns, for a screen that opens on a day. */
    fun look(on: LocalDate?, atOnce: Boolean = false) {
        if (day.value == on) return
        day.value = on
        if (atOnce) page = firstPage()
    }

    // ---------------------------------------------------------------- add

    /** What came of an Add: null when it is on the calendar, else a sentence. [maybe]: it may be there all the same. */
    class AddTrouble(val text: String, val maybe: Boolean)

    /** [changed]: an earlier try of the same sheet got no answer and said something else, so it may stand beside this one. */
    suspend fun add(new: AgendaNew, changed: Boolean): AddTrouble? = scope.async {
        val result = attempt { withTimeoutOrNull(ADD_MS) { Agenda.add(context, new, server) } }
        val item = result.getOrNull() ?: return@async when (val error = result.exceptionOrNull()) {
            is ConnectException, is UnknownHostException, is NoRouteToHostException ->
                AddTrouble("Not added: the calendar can't be reached. Check that this phone is online and Tailscale is on.", maybe = false)
            is HttpStatusException -> if (error.code < 500) AddTrouble("Not added. ${error.message}", maybe = false) else null
            else -> null
        } ?: AddTrouble("No answer from the calendar, so it may not be added. Add it again: it can't end up there twice.", maybe = true)
        sayAdded(item)
        scope.launch {
            send()
            // The server takes writes one at a time, so an earlier try is in the list by now if it ever arrived.
            if (changed) store.state.value?.items.orEmpty().filter { it.open && it.source == new.source && it.uid != item.uid }
                .forEach { change(it, AgendaChange.Drop, 1) }
        }
        null
    }.await()

    private fun sayAdded(item: AgendaItem) {
        val word = dayWord(dayOf(item.start, zone()), dayOf(now(), zone()))
        val said = if (item.source.orEmpty().startsWith("mail:") && AgendaAlarms.spent(item, now())) "Added, rings in 1 hour" else "Added for $word"
        bar = AgendaBar(said, item.title) { change(item, AgendaChange.Drop, 1); bar = null }
    }

    // ---------------------------------------------------------------- offers from the mail

    /** Null while its Add is under way: one answer at a time. */
    private fun offer(id: Long): AgendaOffer? =
        if (asking.value[id]?.trouble == null && id in asking.value) null else store.state.value?.offered?.find { it.id == id }

    /** Only the server can add it, so the card stays until it has. */
    fun accept(id: Long) {
        val offer = offer(id) ?: return
        asking.update { it + (id to OfferTry()) }
        scope.launch {
            var item: AgendaItem? = null
            val error = attempt {
                withTimeoutOrNull(ADD_MS) { item = Agenda.accept(context, id, server); true } ?: throw IOException("No answer in time.")
            }.exceptionOrNull()
            val code = (error as? HttpStatusException)?.code
            when {
                error == null -> item?.takeIf { it.open }?.let(::sayAdded) ?: run { bar = AgendaBar("Added before, then removed", offer.title, null) }
                code == 409 || code == 404 -> {
                    attempt { Agenda.settle(context) { it.without(id) } }
                    bar = AgendaBar(if (code == 409) "Already on your agenda" else "No longer offered", offer.title, null)
                }
                else -> asking.update { it + (id to OfferTry(when {
                    error is ConnectException || error is UnknownHostException || error is NoRouteToHostException -> "Not added: the calendar can't be reached."
                    code != null && code < 500 -> "Not added. ${error.message}"
                    else -> "No answer from the calendar. Add it again: it can't end up there twice."
                })) }
            }
            if (error == null || code == 409 || code == 404) asking.update { it - id }
            // Also after no answer: if it did arrive, the list brings the to-do and takes the card away.
            send()
        }
    }

    /**
     * The card goes at once, and that is saved. The server is told when the bar with its Undo is gone, by the first sync
     * from then on: this one, or any later one when the app has died meanwhile.
     */
    fun decline(id: Long) {
        val offer = offer(id) ?: return
        val sendAt = System.currentTimeMillis() + declineMs
        val said = AgendaBar("Not needed", offer.title) {
            if (store.state.value?.declined.orEmpty().any { it.id == id && it.sentAt != null })
                failed = "Too late to undo: \"${offer.title}\" is gone from the list. Its email is still in Mail."
            save(offer) { it.undeclined(id) }; bar = null
        }
        bar = said
        asking.update { it - id }
        val saved = save(offer) { it.declined(id, sendAt) }
        scope.launch {
            saved.join()
            delay(sendAt - System.currentTimeMillis() - declineMs / 10)
            if (bar === said) bar = null
            delay(sendAt - System.currentTimeMillis() + 1)
            if (store.state.value?.declined.orEmpty().any { it.id == id }) send()
        }
    }

    private fun save(offer: AgendaOffer, change: (AgendaState) -> AgendaState) = scope.launch(start = CoroutineStart.UNDISPATCHED) {
        order.withLock { attempt { Agenda.settle(context, change = change) }.onFailure { failed = unsaved(offer.title) } }
    }
}
