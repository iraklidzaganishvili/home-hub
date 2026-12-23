package com.ikohub.mail

import androidx.compose.runtime.Immutable
import com.ikohub.HubApi
import com.ikohub.HubConfig
import com.ikohub.HttpStatusException
import com.ikohub.bodyOrThrow
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import org.json.JSONArray
import org.json.JSONObject

// The Mail tab's data: hub-api `/api/mail` (a page of the list) and `/api/mail/{id}` (one email with its text).

@Immutable
internal data class MailItem(val id: Long, val at: Instant, val mailbox: String, val sender: String, val subject: String,
    val level: String?, val summary: String, val deadline: LocalDate?, val files: List<String>)
internal data class MailPage(val items: List<MailItem>, val next: String?, val lastOk: Instant?)
internal data class MailText(val item: MailItem, val from: String, val body: String, val gmail: String?)

/** The chips, in their order. Every one is a question hub-api answers itself, so paging stays exact. */
internal enum class MailFilter(val label: String, val query: Map<String, String>) {
    Important("Needs you", mapOf("level" to "important,urgent")),
    All("All", emptyMap()),
    School("School", mapOf("mailbox" to "School")),
    Work("Work", mapOf("mailbox" to "Work")),
    Gmail("Gmail", mapOf("mailbox" to "Gmail")),
}

private fun JSONObject.text(name: String): String? = if (isNull(name)) null else optString(name).trim().takeIf { it.isNotEmpty() }
private fun JSONObject.instant(name: String): Instant? = text(name)?.let { runCatching { Instant.parse(it) }.getOrNull() }

/** `"Name" <a@b>` -> Name; a bare address stays as it is. */
internal fun senderName(sender: String?): String {
    val name = sender.orEmpty().substringBefore('<').trim().trim('"').trim()
    return name.ifEmpty { sender.orEmpty().substringAfter('<').substringBefore('>').trim() }.ifEmpty { "Unknown sender" }
}

/** Older summaries carry Markdown links and bold. */
internal fun plain(text: String): String =
    text.replace(Regex("""\[([^\]]+)]\([^)]*\)"""), "$1").replace("**", "").replace(Regex("""\s+"""), " ").trim()

private fun item(json: JSONObject): MailItem? {
    val id = json.optLong("id", 0).takeIf { it > 0 } ?: return null
    val at = json.instant("received_at") ?: return null
    val files = json.optJSONArray("attachments") ?: JSONArray()
    return MailItem(id, at, json.text("mailbox") ?: "Gmail", senderName(json.text("sender")), json.text("subject") ?: "(no subject)",
        json.text("level"), plain(json.text("summary") ?: json.text("snippet").orEmpty()),
        json.text("deadline")?.let { runCatching { LocalDate.parse(it) }.getOrNull() }, (0 until files.length()).map(files::optString))
}

internal fun parseMailPage(raw: String): MailPage {
    val json = JSONObject(raw)
    val rows = json.optJSONArray("mail") ?: JSONArray()
    return MailPage((0 until rows.length()).mapNotNull { rows.optJSONObject(it)?.let(::item) }, json.text("next"), json.instant("last_ok"))
}

internal fun parseMailText(raw: String): MailText? {
    val json = JSONObject(raw)
    val item = item(json) ?: return null
    return MailText(item.copy(summary = plain(json.text("summary").orEmpty())), json.text("sender").orEmpty(), json.optString("body").trim(), json.text("gmail"))
}

/** The newest page over what is already shown: new mail and labels come in, older pages stay loaded. */
internal fun refreshed(shown: MailPage?, top: MailPage): MailPage {
    val last = top.items.lastOrNull()
    if (shown == null || last == null || top.next == null) return top
    val known = top.items.mapTo(HashSet(), MailItem::id)
    val older = shown.items.filter { it.id !in known && (it.at < last.at || (it.at == last.at && it.id < last.id)) }
    // Nothing older shown, or a whole page of new mail between the two: continue from the new page.
    if (older.isEmpty() || shown.items.none { it.id in known }) return top
    return MailPage(top.items + older, shown.next, top.lastOk)
}

internal fun appended(shown: MailPage, older: MailPage): MailPage {
    val known = shown.items.mapTo(HashSet(), MailItem::id)
    return MailPage(shown.items + older.items.filter { it.id !in known }, older.next, older.lastOk ?: shown.lastOk)
}

internal fun mailTime(at: Instant, now: Instant, zone: ZoneId = ZoneId.systemDefault()): String {
    val time = at.atZone(zone)
    val today = now.atZone(zone).toLocalDate()
    val pattern = when {
        time.toLocalDate() == today -> "h:mm a"
        time.toLocalDate() == today.minusDays(1) -> "'Yesterday'"
        time.year == today.year -> "MMM d"
        else -> "MMM d, yyyy"
    }
    return time.format(DateTimeFormatter.ofPattern(pattern, Locale.US))
}

/** Null while Gmail is checked as it should be (every minute); a warning after 10 minutes without a good check. */
internal fun staleNotice(lastOk: Instant?, now: Instant): String? {
    if (lastOk == null) return null
    val minutes = java.time.Duration.between(lastOk, now).toMinutes()
    return when {
        minutes < 10 -> null
        minutes < 120 -> "Gmail was last checked $minutes min ago. New mail may be missing."
        else -> "Gmail was last checked ${minutes / 60} h ago. New mail may be missing."
    }
}

internal const val UNREACHABLE = "Can't reach the mail server."

/** Why a load failed, in words for the screen: never a status code or an address. */
internal fun mailProblem(error: Throwable): String = when {
    error is HttpStatusException && error.code == 401 -> "The mail server did not accept the API token. Check it in Settings."
    error is HttpStatusException && error.code == 404 -> "This email is no longer there."
    error is HttpStatusException -> "The mail server had a problem."
    error is java.io.IOException -> UNREACHABLE
    error is IllegalArgumentException -> error.message ?: "Mail is not set up. Check Settings."
    else -> "Mail could not be read."
}

/** Where the Mail tab reads from: hub-api, or made-up mail in a test. */
internal interface MailSource {
    suspend fun page(filter: MailFilter, words: String, before: String? = null): MailPage
    suspend fun one(id: Long): MailText
}

internal class MailApi(private val config: HubConfig) : MailSource {
    private val api = HubApi(config)

    override suspend fun page(filter: MailFilter, words: String, before: String?): MailPage {
        val query = filter.query + listOfNotNull(words.trim().takeIf { it.isNotEmpty() }?.let { "q" to it }, before?.let { "before" to it })
        return api.execute(api.request(config.hub, "api", "mail", query = query).build()) { parseMailPage(it.bodyOrThrow().string()) }
    }

    override suspend fun one(id: Long): MailText =
        api.execute(api.request(config.hub, "api", "mail", id.toString()).build()) {
            parseMailText(it.bodyOrThrow().string()) ?: throw java.io.IOException("This email could not be read.")
        }
}
