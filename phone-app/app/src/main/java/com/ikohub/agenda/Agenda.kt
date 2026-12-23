package com.ikohub.agenda

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.PowerManager
import android.provider.Settings
import com.ikohub.HttpStatusException
import com.ikohub.HubConfig
import com.ikohub.attempt
import com.ikohub.notify.HubAlerts
import com.ikohub.notify.NotifyCategory
import com.ikohub.notify.NotifyPrefs
import com.ikohub.hubConfigs
import java.io.File
import java.io.IOException
import java.time.ZoneId
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The agenda on the phone: a saved copy of the user's calendar, reminders the phone fires by itself, and his taps sent back.
 * hub-api wakes the phone when the calendar changed (reason `agenda`, `PhoneWake`); the 15-min worker and opening
 * the app catch what a wake missed. The due moment itself needs no network.
 */
internal object Agenda {
    private const val HOUR_MS = 3600_000L
    private const val MINUTE_MS = 60_000L
    private val syncing = Mutex()
    private val settling = Mutex()
    private val declining = Mutex()
    /** Android's minute between two alerts at full volume, and a little for posting them. */
    private const val APART_MS = 65_000L
    /** All that a sync gives to telling the server what he does not need. */
    private const val DECLINE_MS = 10_000L
    @Volatile private var held: AgendaStore? = null

    fun store(context: Context): AgendaStore = held ?: synchronized(this) {
        held ?: AgendaStore(File(context.applicationContext.filesDir, "agenda.json")).also { held = it }
    }

    /** Read in turn with [settle]: two first reads at once could put an old copy back over a new one. */
    suspend fun state(context: Context): AgendaState = settling.withLock { withContext(Dispatchers.IO) { store(context).read() } }

    /**
     * One [step], then the widget: after the alarms are set and the lock is free, so it can't hold up or break a reminder.
     * [emptied]: Android has just cleared the shade (a restart, an update), so what the user has not answered goes back. A step
     * that finds this out by itself ([shade]) does the same: it may come first, or the first one may not have finished.
     */
    suspend fun settle(context: Context, now: Long = System.currentTimeMillis(), emptied: Boolean = false, change: (AgendaState) -> AgendaState = { it }) =
        withContext(NonCancellable + Dispatchers.IO) {
            try { step(context, now, emptied, change) } finally { AgendaWidget.refresh(context, now) }
        }

    /**
     * Every step goes through here: [change] the state, post what is due, take back what no longer holds, set the next
     * alarm, save. Never cut short half way; if Android ends the app in the middle, or a post or the save fails, the
     * recovery alarm runs it again. Reminders switched off are still remembered, so switching them on later does not
     * bring up old ones.
     */
    private suspend fun step(context: Context, now: Long, emptied: Boolean, change: (AgendaState) -> AgendaState) =
        withContext(NonCancellable + Dispatchers.IO) {
            settling.withLock {
                attempt { AgendaAlarms.recover(context, now) }
                val store = store(context)
                val zone = ZoneId.systemDefault()
                val times = AgendaTimes.read(context)
                val before = store.read()
                val state = change(before).knowing(before, times, now, zone)
                val plan = AgendaAlarms.plan(state.items, state.fired, state.snoozes, now, times, zone)
                val next = listOfNotNull(plan.wakeAt, AgendaMorning.next(now, state.summary.said, times, zone)).minOrNull()
                // First of all: nothing that goes wrong below may cost the next reminder.
                val armed = attempt { AgendaAlarms.arm(context, next) }
                val on = HubAlerts.allowed(context) && NotifyCategory.Agenda in NotifyPrefs.enabled(context)
                val (failed, hush) = if (on) post(context, plan, now) else Posted(emptySet(), true)
                val open = state.items.filter(AgendaItem::open).associateBy(AgendaItem::id)
                val waiting = state.ringing.filter { (id, rang) -> open[id]?.start == rang.start }
                val shade = shade(context)
                val cleared = emptied || shade != state.shade
                val lost = if (on && cleared) (waiting - plan.due.keys).filter { (id, rang) ->
                    attempt { open.getValue(id).let { AgendaNotify.post(context, it, AgendaNotify.text(it, now), silent = true, due = rang.at) } }.isFailure
                } else emptyMap()
                val ringing = if (!on) waiting else
                    waiting + plan.post.filter { it.id !in failed }.associate { it.id to AgendaSnooze(plan.due.getValue(it.id), it.start) }
                // Last of what is posted, so a reminder never loses its sound to it. Once cleared away it is not put back.
                val summary = summarize(context, state.copy(summary = state.summary.copy(up = state.summary.up.takeUnless { cleared })),
                    AgendaMorning.due(now, state.summary.said, times, zone), now, zone, on, hush)
                // A lost copy knows no items, which does not make the shown ones outdated.
                if (state.lastSync != AgendaState.LOST.lastSync) attempt { tidy(context, state, plan, ringing.keys, summary.up != null, now) }
                // What could not be posted has not fired.
                store.write(state.copy(fired = plan.fired.filterTo(HashSet()) { it.id !in failed || it in state.fired },
                    snoozes = plan.snoozes + state.snoozes.filterKeys { it in failed },
                    ringing = ringing, shade = if (lost.isEmpty()) shade else null, summary = summary))
                armed.getOrThrow()
                if (failed.isEmpty() && lost.isEmpty()) AgendaAlarms.recover(context, next)
            }
        }

    /** Another value than last time: a restart or an app update has emptied the shade since. */
    private fun shade(context: Context): String? = attempt {
        "${Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, 0)}/" +
            context.packageManager.getPackageInfo(context.packageName, 0).lastUpdateTime
    }.getOrNull()

    /** [failed]: the ids of items that could not be posted. [hush]: what else comes in this step must make no sound. */
    private data class Posted(val failed: Set<String>, val hush: Boolean)

    /**
     * One sound for all that comes at once: Android plays a second one within a minute at 30 %, mutes a third, and the next
     * reminder, however much later, pays for that. So the sound is an item's own reminder's if there is one, and a ping has
     * none when such a reminder comes within the minute, or could not be posted and is tried again then. Silent too for one
     * that rang already, but whose save never came.
     */
    private fun post(context: Context, plan: AgendaAlarms.Plan, now: Long): Posted {
        val soon = plan.ownAt != null && plan.ownAt - now <= APART_MS
        if (plan.post.isEmpty()) return Posted(emptySet(), soon)
        val shown = attempt { AgendaNotify.shown(context) }.getOrDefault(emptyMap())
        val failed = HashSet<String>()
        var rang = false
        for (item in plan.post) {
            val due = plan.due.getValue(item.id)
            val silent = rang || shown[item.id]?.due == due || item.id !in plan.own && (soon || failed.any { it in plan.own })
            attempt { AgendaNotify.post(context, item, AgendaNotify.text(item, now), silent, due) }
                .onSuccess { if (!silent) rang = true }.onFailure { failed += item.id }
        }
        return Posted(failed, rang || soon || failed.isNotEmpty())
    }

    /**
     * The morning summary for the moment [due], when there is something to say. One that can't be posted is tried again by
     * the next step, whatever wakes that; it never keeps the recovery alarm busy.
     */
    private fun summarize(context: Context, state: AgendaState, due: Long?, now: Long, zone: ZoneId, on: Boolean, hush: Boolean): AgendaSummary {
        val standing = state.summary.copy(up = standing(context, state.summary.up, now, zone))
        // Without a list there is nothing to say yet; it may come in a minute.
        if (due == null || !state.synced) return standing
        return attempt {
            val words = if (on) morningWords(state, now, zone) else null
            if (words == null) standing.copy(said = due)
            else {
                AgendaNotify.postMorning(context, words, due, now, dayOf(now, zone).plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli(),
                    silent = hush || AgendaNotify.morning(context) == due)
                AgendaSummary(due, now)
            }
        }.getOrDefault(standing)
    }

    /** [up] while that summary is still in the shade, else null. Android reports it only a while after it was posted. */
    private fun standing(context: Context, up: Long?, now: Long, zone: ZoneId): Long? = up?.takeIf {
        dayOf(it, zone) == dayOf(now, zone) && (now - it in 0 until MINUTE_MS || attempt { AgendaNotify.morning(context) }.getOrNull() != null)
    }

    /** The shade follows the list; "tomorrow" turns into "today" without a sound. */
    private fun tidy(context: Context, state: AgendaState, plan: AgendaAlarms.Plan, ringing: Set<String>, morning: Boolean, now: Long) {
        val posted = plan.post.mapTo(HashSet(), AgendaItem::id)
        val shown = AgendaNotify.shown(context) - posted
        val outdated = AgendaNotify.outdated(shown, state.items)
        AgendaNotify.cancel(context, outdated, ringing, morning)
        // One put off for an hour may still be reported as shown right after it was cancelled.
        state.items.filter { it.id in shown && it.id !in outdated && it.id !in plan.snoozes }.forEach {
            val text = AgendaNotify.text(it, now)
            val was = shown.getValue(it.id)
            if (text != was.text) AgendaNotify.post(context, it, text, silent = true, due = was.due)
        }
    }

    /**
     * Sends the user's waiting edits, reads the list, and settles. Throws when the list could not be read or an edit is still
     * waiting, so the caller tries again; the saved copy and its alarms hold either way. What he said no to goes last,
     * out of the lock and never a reason to fail: by then every reminder is set.
     */
    suspend fun sync(context: Context, config: HubConfig, server: AgendaServer = AgendaApi(config)) {
        if (config.token.isBlank() || !HubAlerts.networkAllowed(context)) return syncing.withLock { settle(context) }
        syncing.withLock { read(context, server) }
        attempt { withTimeoutOrNull(DECLINE_MS) { sendDeclines(context, server) } }
        if (store(context).read().unsent.isNotEmpty()) throw IOException("A change to the agenda is still waiting to be sent.")
    }

    private suspend fun read(context: Context, server: AgendaServer) {
        val result = attempt {
            val refused = send(context, server)
            val list = server.list()
            settle(context) { it.received(list, refused, System.currentTimeMillis()) }
        }
        if (result.isFailure) settle(context)
        result.getOrThrow()
    }

    /** Returns the edits the server will never take (the item is gone, or it repeats). The rest wait for the next sync. */
    private suspend fun send(context: Context, server: AgendaServer): Set<AgendaEdit> {
        val refused = HashSet<AgendaEdit>()
        val waiting = settling.withLock { withContext(Dispatchers.IO) { store(context).read() } }.unsent
        for (edit in waiting) {
            val from = System.currentTimeMillis()
            attempt { server.send(edit) }
                .onSuccess { settle(context) { it.sent(edit, from) } }
                .onFailure { if (it is HttpStatusException && it.code in setOf(400, 404, 409)) refused += edit }
        }
        return refused
    }

    /** One that gets no answer waits for the next sync. */
    private suspend fun sendDeclines(context: Context, server: AgendaServer) = declining.withLock {
        for (no in state(context).declinesDue(System.currentTimeMillis())) {
            attempt { server.answer(no.id, false) }
                .onSuccess { settle(context) { it.declineSent(no.id, System.currentTimeMillis()) } }
                // Gone, or added after all: then its to-do is in the list that has just come.
                .onFailure { if (it is HttpStatusException && it.code in setOf(400, 404, 409)) settle(context) { state -> state.without(no.id) } }
        }
    }

    /** For the open app: call it whenever the app comes to the front. Returns at once. */
    fun start(context: Context) {
        val app = context.applicationContext
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            // The alarm first: Android drops alarms when the app is force-stopped, and the server may be out of reach.
            attempt { opened(app) }
            attempt { sync(app, app.hubConfigs().first()) }
        }
    }

    /** He is in the app now: the morning summary has done its work, also one that was just about to come. */
    suspend fun opened(context: Context, now: Long = System.currentTimeMillis()) = settle(context, now) { state ->
        state.copy(summary = AgendaSummary(AgendaMorning.due(now, state.summary.said, AgendaTimes.read(context), ZoneId.systemDefault()) ?: state.summary.said))
    }

    /** The summary posted at [up] was swiped away or its day is over. A newer one stays. */
    suspend fun morningGone(context: Context, up: Long, now: Long = System.currentTimeMillis()) =
        settle(context, now) { if (it.summary.up == up) it.copy(summary = it.summary.copy(up = null)) else it }

    /** Other times in Settings: kept at once, and the alarm moves along. Returns at once. */
    fun retime(context: Context, times: AgendaTimes) {
        val app = context.applicationContext
        AgendaTimes.save(app, times)
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch { attempt { settle(app) } }
    }

    /**
     * Shows at once and is saved; [sync] sends it. Put off tonight until tomorrow night, "the day before" is already
     * past: the user just chose that time, so it does not ring for it. The last minute still rings: an Undo can put an item
     * back whose moment came while it was away. With all of them past ("Tonight" at 9 PM) it rings in an hour, or at its
     * time if that is sooner, else it never would.
     */
    suspend fun edit(context: Context, uid: String, change: AgendaChange, value: Long) {
        val now = System.currentTimeMillis()
        settle(context, now) { state ->
            val next = state.edited(AgendaEdit(uid, change, value, now))
            if (change != AgendaChange.Move) next
            else next.copy(fired = next.fired + AgendaAlarms.past(next.items.filter { it.uid == uid }, now - MINUTE_MS),
                snoozes = next.snoozes + next.items.filter { it.uid == uid && it.open && it.start > now && it.remind.isNotEmpty() && AgendaAlarms.spent(it, now) }
                    .associate { it.id to AgendaSnooze(minOf(now + HOUR_MS, it.start), it.start) })
        }
    }

    /**
     * Puts a new item on the calendar and shows it at once. Throws when the server did not confirm it; it may be there
     * all the same, so the next try sends the same [new].
     */
    suspend fun add(context: Context, new: AgendaNew, server: AgendaServer): AgendaItem =
        // Under the sync's lock: a list read before the item existed must not land after it and take it away again.
        syncing.withLock {
            val item = server.add(new)
            // Added is added, also when this phone can't save it now: the next list brings it.
            attempt { settle(context) { it.added(item) } }
            item
        }

    /**
     * Puts an offer on the calendar, as [add] does. The server gives every one the same reminders, so one whose moment is
     * past does not ring: the user has just read it. When all are past it rings in an hour, else it never would. Null: it was
     * added before and is off the calendar now.
     */
    suspend fun accept(context: Context, offer: Long, server: AgendaServer): AgendaItem? = syncing.withLock {
        val item = server.answer(offer, true)
        val now = System.currentTimeMillis()
        attempt {
            settle(context, now) { state ->
                val next = state.without(offer)
                if (item == null) next
                else next.added(item).copy(fired = next.fired + AgendaAlarms.past(listOf(item), now - MINUTE_MS),
                    snoozes = if (item.open && AgendaAlarms.spent(item, now)) next.snoozes + (item.id to AgendaSnooze(now + HOUR_MS, item.start))
                        else next.snoozes)
            }
        }
        item
    }

    suspend fun done(context: Context, id: String) {
        val uid = settling.withLock { withContext(Dispatchers.IO) { store(context).read() } }.items.find { it.id == id }?.uid
        if (uid != null) edit(context, uid, AgendaChange.Done, 1)
        close(context, id)
    }

    private suspend fun close(context: Context, id: String) = settling.withLock {
        withContext(Dispatchers.IO) {
            val state = store(context).read()
            AgendaNotify.cancel(context, setOf(id), state.ringing.keys, standing(context, state.summary.up, System.currentTimeMillis(), ZoneId.systemDefault()) != null)
        }
    }

    /** the user has seen it and wants it gone: a restart does not bring it back. */
    suspend fun swiped(context: Context, id: String) = settle(context) { it.copy(ringing = it.ringing - id) }

    suspend fun snooze(context: Context, id: String) {
        val now = System.currentTimeMillis()
        settle(context, now) { state ->
            val item = state.items.find { it.id == id } ?: return@settle state
            state.copy(snoozes = state.snoozes + (id to AgendaSnooze(now + HOUR_MS, item.start)), ringing = state.ringing - id)
        }
        close(context, id)
    }
}

/**
 * The agenda alarms, the notification's Done and In 1 hour, and the moments Android forgets or shifts alarms: a restart,
 * an app update, a new time or time zone. Declared in the manifest, so it also runs when the app's process was dead.
 */
class AgendaReceiver : BroadcastReceiver() {
    companion object {
        const val ALARM = "com.ikohub.agenda.ALARM"
        const val RECOVER = "com.ikohub.agenda.RECOVER"
        const val DONE = "com.ikohub.agenda.DONE"
        const val SNOOZE = "com.ikohub.agenda.SNOOZE"
        const val SWIPED = "com.ikohub.agenda.SWIPED"
        const val MORNING_GONE = "com.ikohub.agenda.MORNING_GONE"
        private const val WORK_MS = 8_000L
    }

    override fun onReceive(context: Context, intent: Intent) {
        val app = context.applicationContext
        val id = intent.getStringExtra(AgendaNotify.ID)
        val lock = app.getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "ikohub:agenda")
        lock.acquire(WORK_MS + 2_000)
        val pending = goAsync()
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            try {
                when {
                    intent.action == DONE && id != null -> {
                        attempt { Agenda.done(app, id) }
                        // Offline, or the server is slow: the 15-min worker sends it.
                        runCatching { withTimeout(WORK_MS) { Agenda.sync(app, app.hubConfigs().first()) } }
                    }
                    intent.action == SNOOZE && id != null -> attempt { Agenda.snooze(app, id) }
                    intent.action == SWIPED && id != null -> attempt { Agenda.swiped(app, id) }
                    intent.action == MORNING_GONE && id != null -> attempt { Agenda.morningGone(app, id.toLong()) }
                    else -> attempt {
                        Agenda.settle(app, emptied = intent.action == Intent.ACTION_BOOT_COMPLETED || intent.action == Intent.ACTION_MY_PACKAGE_REPLACED)
                    }
                }
            } finally {
                if (lock.isHeld) lock.release()
                pending?.finish()
            }
        }
    }
}
