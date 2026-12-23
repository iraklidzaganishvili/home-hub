package com.ikohub.agenda

import com.ikohub.HubApi
import com.ikohub.HubConfig
import com.ikohub.bodyOrThrow
import java.io.IOException
import java.time.LocalDate
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject

// the user's calendar as hub-api serves it (`/api/agenda`): to-dos and events. Times are epoch ms; the server does the
// calendar maths (recurring items arrive as one item per occurrence).

/** [id] is one occurrence, [uid] is what the write routes take. A to-do's [start] is the moment to do it by. */
internal data class AgendaItem(val id: String, val uid: String, val todo: Boolean, val title: String, val notes: String?,
    val location: String?, val start: Long, val end: Long, val allDay: Boolean, val day: LocalDate?, val hard: LocalDate?,
    val done: Boolean, val dropped: Boolean, val remind: List<Int>, val source: String?, val link: String?,
    val recurring: Boolean) {
    val open get() = !done && !dropped
}

/**
 * A deadline the server found in an email, offered once. Not an item: nothing rings for it until the server took his Add.
 * [title] and [why] come from a model that read a stranger's email: plain text, never a link. [start]: the do-by moment
 * the item would get.
 */
internal data class AgendaOffer(val id: Long, val title: String, val why: String?, val start: Long, val hard: LocalDate?, val mailId: Long?)

/** [syncedAt]: when the server last read the calendar, on its clock. */
internal data class AgendaList(val syncedAt: Long, val stale: Boolean, val items: List<AgendaItem>, val offers: List<AgendaOffer> = emptyList())

private fun JSONObject.text(name: String): String? =
    if (isNull(name)) null else optString(name).trim().takeIf { it.isNotEmpty() }
private fun JSONObject.number(name: String): Long? = (opt(name) as? Number)?.toLong()
private fun JSONObject.date(name: String): LocalDate? = text(name)?.let { runCatching { LocalDate.parse(it) }.getOrNull() }

internal fun JSONArray?.objects(): List<JSONObject> = if (this == null) emptyList() else (0 until length()).mapNotNull(::optJSONObject)

/** Null when it lacks what a reminder needs (an id and a start). */
internal fun parseAgendaItem(json: JSONObject): AgendaItem? {
    val id = json.text("id") ?: return null
    val start = json.number("start") ?: return null
    val remind = json.optJSONArray("remind") ?: JSONArray()
    return AgendaItem(id, json.text("uid") ?: id, json.text("kind") == "todo", json.text("title") ?: "(no title)",
        json.text("notes"), json.text("location"), start, json.number("end") ?: start, json.optBoolean("allDay"),
        json.date("day"), json.date("hard"), json.optBoolean("done"), json.optBoolean("dropped"),
        (0 until remind.length()).mapNotNull { (remind.opt(it) as? Number)?.toInt() }.distinct(),
        json.text("source"), json.text("link"), json.optBoolean("recurring"))
}

/** The same shape the server sends, so the saved copy goes through [parseAgendaItem] too. */
internal fun AgendaItem.json(): JSONObject = JSONObject().put("id", id).put("uid", uid).put("kind", if (todo) "todo" else "event")
    .put("title", title).put("notes", notes).put("location", location).put("start", start).put("end", end)
    .put("allDay", allDay).put("day", day?.toString()).put("hard", hard?.toString()).put("done", done)
    .put("dropped", dropped).put("remind", JSONArray(remind)).put("source", source).put("link", link)
    .put("recurring", recurring)

private fun String.oneLine() = replace(Regex("\\s+"), " ")

/** Null when it lacks what an offer needs. */
internal fun parseAgendaOffer(json: JSONObject): AgendaOffer? {
    val id = json.number("id") ?: return null
    val title = json.text("title")?.oneLine() ?: return null
    val start = json.number("start") ?: return null
    return AgendaOffer(id, title, json.text("why")?.oneLine(), start, json.date("hard"), json.number("mailId")?.takeIf { it > 0 })
}

internal fun AgendaOffer.json(): JSONObject = JSONObject().put("id", id).put("title", title).put("why", why).put("start", start)
    .put("hard", hard?.toString()).put("mailId", mailId)

/**
 * Throws on an answer that is not a list, so it never replaces the saved copy; one bad item is only skipped. A server
 * from before the offers sends none, and nothing in them can cost the items.
 */
internal fun parseAgendaList(raw: String): AgendaList {
    val json = JSONObject(raw)
    val rows = json.optJSONArray("items") ?: throw IOException("The agenda could not be read.")
    val items = rows.objects().mapNotNull(::parseAgendaItem).distinctBy(AgendaItem::id)
    if (items.isEmpty() && rows.length() > 0) throw IOException("The agenda could not be read.")
    val offers = json.optJSONArray("suggestions").objects().mapNotNull(::parseAgendaOffer).distinctBy(AgendaOffer::id)
    return AgendaList(json.number("syncedAt") ?: 0, json.optBoolean("stale"), items, offers)
}

/** [route] is also how the saved copy names it, so it never changes. */
internal enum class AgendaChange(val route: String) { Done("done"), Drop("drop"), Move("move") }

/**
 * One change the user made on the phone, at [at] (it tells two taps apart). [value]: 1/0 for done and drop, the new start for
 * a move. [sentAt]: when it went to the server; null = still to send.
 */
internal data class AgendaEdit(val uid: String, val change: AgendaChange, val value: Long, val at: Long, val sentAt: Long? = null) {
    fun applyTo(item: AgendaItem): AgendaItem = when {
        item.uid != uid -> item
        change == AgendaChange.Done -> item.copy(done = value != 0L)
        change == AgendaChange.Drop -> item.copy(dropped = value != 0L)
        item.start == value -> item
        // An event keeps its length; the server works out the new day.
        else -> item.copy(start = value, end = item.end + (value - item.start), day = null)
    }

    val body: JSONObject get() = when (change) {
        AgendaChange.Done -> JSONObject().put("done", value != 0L)
        AgendaChange.Drop -> JSONObject().put("dropped", value != 0L)
        AgendaChange.Move -> JSONObject().put("start", value)
    }
}

/**
 * Something the user adds on the phone. [source] names the sheet it was typed in, down to the second: the server makes an
 * item's id from the whole request, so one sheet sent twice is one item, and the same words typed again another day are
 * a new one, not the old one he has already ticked.
 */
internal data class AgendaNew(val title: String, val todo: Boolean, val start: Long, val end: Long?, val location: String?,
    val hard: LocalDate?, val remind: List<Int>, val source: String) {
    val body: JSONObject get() = JSONObject().put("title", title).put("kind", if (todo) "todo" else "event").put("start", start)
        .put("end", end).put("location", location).put("hard", hard?.toString()).put("remind", JSONArray(remind)).put("source", source)
}

internal interface AgendaServer {
    suspend fun list(): AgendaList
    /** Returns the new item. Safe to repeat with the very same [new]. */
    suspend fun add(new: AgendaNew): AgendaItem
    /** Safe to repeat: the server gives the same result for the same change. */
    suspend fun send(edit: AgendaEdit)
    /** the user's word on an offer. Returns the item an Add made, null when it was added before and is off the calendar now. Safe to repeat. */
    suspend fun answer(offer: Long, add: Boolean): AgendaItem?
}

internal class AgendaApi(private val config: HubConfig) : AgendaServer {
    private val api = HubApi(config)

    override suspend fun list(): AgendaList =
        api.execute(api.request(config.hub, "api", "agenda").build()) { parseAgendaList(it.bodyOrThrow().string()) }

    override suspend fun add(new: AgendaNew): AgendaItem =
        api.execute(api.request(config.hub, "api", "agenda").post(new.body.sent()).build()) {
            parseAgendaItem(JSONObject(it.bodyOrThrow().string())) ?: throw IOException("The new item could not be read.")
        }

    override suspend fun send(edit: AgendaEdit) {
        api.execute(api.request(config.hub, "api", "agenda", edit.uid, edit.change.route).post(edit.body.sent()).build()) { }
    }

    override suspend fun answer(offer: Long, add: Boolean): AgendaItem? =
        api.execute(api.request(config.hub, "api", "agenda", "suggestions", "$offer").post(JSONObject().put("add", add).sent()).build()) {
            val item = JSONObject(it.bodyOrThrow().string()).optJSONObject("item")
            if (item == null) null else parseAgendaItem(item) ?: throw IOException("The new item could not be read.")
        }

    private fun JSONObject.sent() = toString().toRequestBody("application/json".toMediaType())
}
