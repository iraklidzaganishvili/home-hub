package com.ikohub.agenda

import com.ikohub.attempt
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.time.ZoneId
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject

/** A reminder moment of one item. Moving the item gives it new moments, which fire on their own. */
internal data class AgendaMoment(val id: String, val at: Long)

/** "In 1 hour": ring again at [at], unless the item was moved away from [start] meanwhile. */
internal data class AgendaSnooze(val at: Long, val start: Long)

/** "Not needed" to an offer: told to the server from [sendAt] on, so until then an Undo needs no server. [sentAt]: null = still to send. */
internal data class AgendaDecline(val id: Long, val sendAt: Long, val sentAt: Long? = null)

/** The longest a decline is held back. */
internal const val DECLINE_HOLD_MS = 10_000L

/**
 * Everything the phone keeps about the agenda. [saved]: the items as the server last sent them; [items] is what the user
 * should see, with his own [edits] on top. [lastSync] (phone clock) is null until the first list arrived; see also [LOST].
 * [refused]: a sentence for each change the calendar would not take, until the user has seen it. [offers]: deadlines from his mail as
 * the server last sent them; [offered] is without those he [declined]. [ringing]: reminders that rang ([AgendaSnooze.at]) and
 * are not answered yet, to put back when a restart or an update has emptied the shade: [shade] is then another one.
 * [times], [zone]: those the last step went by (what the user chose is in [AgendaTimes.read]); null before the first one that knew any.
 */
internal data class AgendaState(val saved: List<AgendaItem> = emptyList(), val syncedAt: Long = 0, val lastSync: Long? = null,
    val fired: Set<AgendaMoment> = emptySet(), val snoozes: Map<String, AgendaSnooze> = emptyMap(),
    val edits: List<AgendaEdit> = emptyList(), val refused: List<String> = emptyList(),
    val offers: List<AgendaOffer> = emptyList(), val declined: List<AgendaDecline> = emptyList(),
    val ringing: Map<String, AgendaSnooze> = emptyMap(), val shade: String? = null,
    val times: AgendaTimes? = null, val summary: AgendaSummary = AgendaSummary(), val zone: String? = null) {
    val items: List<AgendaItem> by lazy { saved.map { item -> edits.fold(item) { shown, edit -> edit.applyTo(shown) } } }
    val unsent: List<AgendaEdit> get() = edits.filter { it.sentAt == null }
    val offered: List<AgendaOffer> get() = offers.filter { offer -> declined.none { it.id == offer.id } }

    /** No longer in the user's agenda. A repeating item has an id for each occurrence, all new ones once the series moves: that one is still there. */
    fun gone(id: String) = synced && items.none { it.id == id || it.uid == id || id.startsWith("${it.uid}_") }

    fun added(item: AgendaItem) = copy(saved = saved.filterNot { it.id == item.id } + item)
    /** The server has settled this offer, or never had it. */
    fun without(offer: Long) = copy(offers = offers.filterNot { it.id == offer }, declined = declined.filterNot { it.id == offer })
    fun declined(offer: Long, sendAt: Long) = copy(declined = declined.filterNot { it.id == offer } + AgendaDecline(offer, sendAt))
    /** Too late once it is sent: the server has no way back. */
    fun undeclined(offer: Long) = copy(declined = declined.filterNot { it.id == offer && it.sentAt == null })
    fun declineSent(offer: Long, at: Long) = copy(declined = declined.map { if (it.id == offer) it.copy(sentAt = at) else it })
    /** A clock set back must not hold one for longer. */
    fun declinesDue(now: Long) = declined.filter { it.sentAt == null && now !in (it.sendAt - DECLINE_HOLD_MS) until it.sendAt }

    /** What a step knows at its start. Whatever is past already when it first hears of it, against [before], does not ring. */
    fun knowing(before: AgendaState, times: AgendaTimes, now: Long, zone: ZoneId): AgendaState {
        val from = before.zone?.takeIf { it != zone.id }?.let { runCatching { ZoneId.of(it) }.getOrNull() }
        return copy(times = times, zone = zone.id,
            fired = fired + AgendaAlarms.overtaken(before.items, before.times, items, times, now, zone) +
                (if (from == null) emptySet() else AgendaAlarms.carried(items, fired, before.times ?: times, from, times, zone)),
            summary = summary.copy(said = AgendaMorning.said(summary.said, before.times, times, now, zone)))
    }

    /** A later change of the same thing replaces the earlier one. */
    fun edited(edit: AgendaEdit) = copy(edits = edits.filterNot { it.uid == edit.uid && it.change == edit.change } + edit)

    /** [edit] reached the server at [at]. A newer change made while it was on its way stays unsent. */
    fun sent(edit: AgendaEdit, at: Long) = copy(edits = edits.map { if (it == edit) it.copy(sentAt = at) else it })

    /**
     * A list from the server replaces the saved one. Edits the server said no to ([refused]) are gone; unsent ones stay
     * on top; a sent one stays on top until a list shows it, or was read from the calendar after it was sent. On the
     * very first list, reminders already past are remembered without a sound; after a [LOST] copy they are not, so what
     * came due meanwhile still rings if it is not too late.
     */
    fun received(list: AgendaList, refused: Set<AgendaEdit>, now: Long): AgendaState {
        val left = edits.filter { edit ->
            when (edit.sentAt) {
                null -> edit !in refused
                // The two clocks can disagree: a day is the most an edit can hide what the server says.
                else -> edit.sentAt > list.syncedAt && edit.sentAt in (now - DAY_MS)..now &&
                    list.items.any { edit.applyTo(it) != it }
            }
        }
        // One sent hides its offer until a list comes without it; the list on its way may be from before.
        val no = declined.filter { it.sentAt == null || now - it.sentAt in 0 until DAY_MS && list.offers.any { offer -> offer.id == it.id } }
        // Not needed on one whose Add did arrive after all, though its answer was lost.
        val stayed = offers.filter { offer -> declined.any { it.id == offer.id } && list.offers.none { it.id == offer.id } &&
            offer.mailId != null && list.items.any { it.open && it.source == "mail:${offer.mailId}" } }
            .map { "\"${it.title}\" had been added already. Drop it if you don't need it." }
        val said = edits.filter { it in refused }.mapNotNull { refusal(it, list.items) } + stayed
        val next = copy(saved = list.items, syncedAt = list.syncedAt, lastSync = now, edits = left, refused = (this.refused + said).distinct(),
            offers = list.offers, declined = no)
        return if (lastSync == null) next.copy(fired = next.fired + AgendaAlarms.past(next.items, now)) else next
    }

    /** Null when the list says the same as the change, or the item it closed is gone anyway. */
    private fun refusal(edit: AgendaEdit, list: List<AgendaItem>): String? {
        val title = saved.find { it.uid == edit.uid }?.title ?: return null
        val item = list.find { it.uid == edit.uid }
        return when {
            item == null -> if (edit.change == AgendaChange.Move) "\"$title\" is no longer on the calendar." else null
            edit.applyTo(item) != item -> "\"$title\" did not change: the calendar would not take it."
            else -> null
        }
    }

    fun json(): JSONObject = JSONObject()
        .put("items", JSONArray(saved.map(AgendaItem::json))).put("syncedAt", syncedAt).put("lastSync", lastSync)
        .put("fired", JSONArray(fired.map { JSONObject().put("id", it.id).put("at", it.at) }))
        .put("snoozes", JSONArray(snoozes.map { (id, it) -> JSONObject().put("id", id).put("at", it.at).put("start", it.start) }))
        .put("ringing", JSONArray(ringing.map { (id, it) -> JSONObject().put("id", id).put("at", it.at).put("start", it.start) }))
        .put("edits", JSONArray(edits.map {
            JSONObject().put("uid", it.uid).put("change", it.change.route).put("value", it.value).put("at", it.at).put("sentAt", it.sentAt)
        }))
        .put("refused", JSONArray(refused)).put("shade", shade)
        .put("times", times?.json()).put("zone", zone).put("summary", JSONObject().put("said", summary.said).put("up", summary.up))
        .put("offers", JSONArray(offers.map(AgendaOffer::json)))
        .put("declined", JSONArray(declined.map { JSONObject().put("id", it.id).put("sendAt", it.sendAt).put("sentAt", it.sentAt) }))

    companion object {
        const val DAY_MS = 86_400_000L

        /** There was a saved copy and it can't be read. Unlike a new phone, this one has synced before. */
        val LOST = AgendaState(lastSync = 0)

        fun parse(raw: String): AgendaState {
            val json = JSONObject(raw)
            fun <T : Any> rows(name: String, read: (JSONObject) -> T?): List<T> =
                json.optJSONArray(name).objects().mapNotNull { row -> runCatching { read(row) }.getOrNull() }
            return AgendaState(rows("items", ::parseAgendaItem), json.optLong("syncedAt"),
                if (json.has("lastSync")) json.getLong("lastSync") else null,
                rows("fired") { AgendaMoment(it.getString("id"), it.getLong("at")) }.toSet(),
                rows("snoozes") { it.getString("id") to AgendaSnooze(it.getLong("at"), it.getLong("start")) }.toMap(),
                rows("edits") {
                    val change = it.getString("change")
                    AgendaEdit(it.getString("uid"), AgendaChange.entries.first { known -> known.route == change }, it.getLong("value"),
                        it.getLong("at"), if (it.has("sentAt")) it.getLong("sentAt") else null)
                },
                json.optJSONArray("refused").let { said -> (0 until (said?.length() ?: 0)).map { said!!.getString(it) } },
                rows("offers", ::parseAgendaOffer),
                rows("declined") { AgendaDecline(it.getLong("id"), it.getLong("sendAt"), if (it.has("sentAt")) it.getLong("sentAt") else null) },
                rows("ringing") { it.getString("id") to AgendaSnooze(it.getLong("at"), it.getLong("start")) }.toMap(),
                if (json.has("shade")) json.getString("shade") else null,
                json.optJSONObject("times")?.let { runCatching { AgendaTimes.parse(it) }.getOrNull() },
                json.optJSONObject("summary")?.let { runCatching { AgendaSummary(it.optLong("said"), if (it.has("up")) it.getLong("up") else null) }.getOrNull() } ?: AgendaSummary(),
                if (json.has("zone")) json.optString("zone") else null)
        }
    }
}

/**
 * The saved copy: one JSON file, replaced whole, so a crash or a full disk never leaves half of it, and a second one
 * like it for when the first can't be read. One user at a time.
 */
internal class AgendaStore(private val file: File) {
    private val backup = File(file.path + ".bak")
    private val held = MutableStateFlow<AgendaState?>(null)
    /** What [file] holds; null when it is missing or unreadable, so the next save writes it. */
    private var onDisk: AgendaState? = null

    /** Null until first read. */
    val state: StateFlow<AgendaState?> = held.asStateFlow()

    fun read(): AgendaState = held.value ?: load().also { held.value = it }

    /** Kept in memory even when saving fails (that throws). */
    fun write(state: AgendaState) {
        held.value = state
        if (state == onDisk) return
        val json = state.json().toString().toByteArray()
        replace(file, json)
        onDisk = state
        // The same state, not the one before it: that one would lack a tap still to be sent. An old backup beats none.
        attempt { replace(backup, json) }
    }

    private fun replace(target: File, json: ByteArray) {
        val part = File(target.path + ".part")
        FileOutputStream(part).use { it.write(json); it.fd.sync() }
        Files.move(part.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    }

    private fun load(): AgendaState {
        onDisk = parse(file)
        return onDisk ?: parse(backup) ?: if (file.exists() || backup.exists()) AgendaState.LOST else AgendaState()
    }

    private fun parse(from: File): AgendaState? = runCatching { AgendaState.parse(from.readText()) }.getOrNull()
}
