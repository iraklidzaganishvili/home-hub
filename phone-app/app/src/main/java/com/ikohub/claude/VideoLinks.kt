package com.ikohub.claude

import java.net.URI
import java.net.URLDecoder

/*
 * Video links in Claude box messages (contract §4, same behaviour as the reference app's the reference app's UI kit VideoLinks.swift):
 * which URLs are videos, the moment a link points at, and the label for it. Pure, so it is unit tested
 * (VideoLinksTest lists the shared vectors). No network: this never fetches anything.
 */

internal object VideoLinks {
    /** A recognised video: [site] is the display name, [id] the video id (or last path part), [seconds] the time. */
    data class Video(val site: String, val id: String, val seconds: Int? = null)

    const val YOUTUBE = "YouTube"
    const val VIMEO = "Vimeo"
    const val TWITCH = "Twitch"
    const val TIKTOK = "TikTok"
    const val FILE = "Video"

    /** Longest time a link may carry (anything larger is not a moment in a video). */
    private const val MAX_SECONDS = 100 * 3600

    private val youtubeHosts = setOf("youtube.com", "www.youtube.com", "m.youtube.com", "music.youtube.com")
    private val youtubeId = Regex("^[A-Za-z0-9_-]{11}$")
    private val digits = Regex("^[0-9]{1,20}$")
    private val vimeoHash = Regex("^[A-Za-z0-9]{1,64}$")
    private val tiktokUser = Regex("^@[A-Za-z0-9._-]{1,64}$")
    private val videoExt = Regex("""\.(mp4|webm|mov|m4v)$""", RegexOption.IGNORE_CASE)
    private val hms = Regex("^(?:([0-9]{1,3})h)?(?:([0-9]{1,4})m)?(?:([0-9]{1,6})s)?$")

    /** The video [url] names, or null when it isn't a recognised video URL (look-alike hosts are rejected). */
    fun parse(url: String): Video? {
        val uri = runCatching { URI(url.trim()) }.getOrNull() ?: return null
        val scheme = uri.scheme?.lowercase() ?: return null
        if (scheme != "https" && scheme != "http") return null
        if (uri.rawUserInfo != null) return null
        if (uri.port != -1 && uri.port != (if (scheme == "https") 443 else 80)) return null // explicit default port only
        val host = uri.host?.lowercase()?.removeSuffix(".") ?: return null
        val parts = (uri.rawPath ?: "").split('/').filter { it.isNotEmpty() }.map(::decode)
        val query = pairs(uri.rawQuery)
        val fragment = pairs(uri.rawFragment)
        // First VALID time wins: `?t=abc&start=10` → 10 (an over-cap value is invalid too).
        val time = listOf(query["t"], query["start"], fragment["t"]).firstNotNullOfOrNull { it?.let(::seconds) }

        val video = when {
            host in youtubeHosts -> when {
                parts.size == 1 && parts[0] == "watch" -> query["v"]?.takeIf(youtubeId::matches)
                parts.size == 2 && (parts[0] == "shorts" || parts[0] == "live") -> parts[1].takeIf(youtubeId::matches)
                else -> null
            }?.let { Video(YOUTUBE, it) }
            host == "youtu.be" || host == "www.youtu.be" -> parts.singleOrNull()?.takeIf(youtubeId::matches)?.let { Video(YOUTUBE, it) }
            // vimeo.com/<digits>, or unlisted vimeo.com/<digits>/<hash> (id = the digits; the chip opens the original URL)
            host == "vimeo.com" || host == "www.vimeo.com" -> parts.takeIf {
                (it.size == 1 || (it.size == 2 && vimeoHash.matches(it[1]))) && digits.matches(it[0])
            }?.let { Video(VIMEO, it[0]) }
            host == "twitch.tv" || host == "www.twitch.tv" || host == "m.twitch.tv" ->
                parts.takeIf { it.size == 2 && it[0] == "videos" && digits.matches(it[1]) }?.let { Video(TWITCH, it[1]) }
            host == "tiktok.com" || host == "www.tiktok.com" || host == "m.tiktok.com" ->
                parts.takeIf { it.size == 3 && tiktokUser.matches(it[0]) && it[1] == "video" && digits.matches(it[2]) }
                    ?.let { Video(TIKTOK, it[2]) }
            else -> null
        } ?: if (scheme == "https" && parts.isNotEmpty() && videoExt.containsMatchIn(parts.last())) Video(FILE, parts.last()) else null
        return video?.copy(seconds = time)
    }

    /** A time value: `754`, `754s`, `754.5`, `12m34s`, `1h2m3s`; null if it isn't one. */
    fun seconds(value: String): Int? {
        val v = value.trim().lowercase()
        if (v.isEmpty()) return null
        Regex("^([0-9]{1,9})(?:\\.[0-9]+)?$").matchEntire(v)?.let { return it.groupValues[1].toLong().cap() }
        val m = hms.matchEntire(v) ?: return null
        if (m.groupValues.drop(1).all { it.isEmpty() }) return null
        val (h, min, s) = m.groupValues.drop(1).map { it.toLongOrNull() ?: 0L }
        return (h * 3600 + min * 60 + s).cap()
    }

    private fun Long.cap(): Int? = takeIf { it in 0..MAX_SECONDS }?.toInt()

    /** `m:ss` under an hour, else `h:mm:ss`. */
    fun label(seconds: Int): String {
        val s = seconds.coerceAtLeast(0)
        val h = s / 3600
        val m = (s % 3600) / 60
        val sec = s % 60
        return if (h > 0) "%d:%02d:%02d".format(h, m, sec) else "%d:%02d".format(m, sec)
    }

    private val timestampText = Regex("^\\d{1,3}:\\d{2}(:\\d{2})?$")

    /**
     * The pill text of a link to [url] with text [text], or null when the link isn't a video moment. See [pillText].
     */
    fun pill(text: String, url: String): String? {
        val seconds = parse(url)?.seconds ?: return null
        return pillText(text, seconds, url)
    }

    /**
     * Link text already a timestamp (`m:ss`, `mm:ss`, `mmm:ss`, `h:mm:ss`; 1–3 digit lead; a leading `▶` is
     * ignored) → `▶ <text>`; empty text or text equal to the URL → `▶ <label>`; otherwise `▶ <label> · <text>`.
     */
    fun pillText(text: String, seconds: Int, url: String? = null): String {
        val t = text.trim().removePrefix("▶").trim()
        return when {
            timestampText.matches(t) -> "▶ $t"
            t.isEmpty() || (url != null && t == url.trim()) -> "▶ ${label(seconds)}"
            else -> "▶ ${label(seconds)} · $t"
        }
    }

    /** A chip under a user message: what it shows and the URL it opens. */
    data class Chip(val video: Video, val url: String) {
        val label: String get() = "▶ ${video.site} · ${shortId(video.id)}"
    }

    private val urlInText = Regex("""https?://[^\s<>()\[\]{}"'`]+""", RegexOption.IGNORE_CASE)

    /** Every distinct recognised video URL in [text] (same site + id counts once), at most [cap]. */
    fun chips(text: String, cap: Int = 4): List<Chip> {
        val out = mutableListOf<Chip>()
        for (m in urlInText.findAll(text)) {
            val url = m.value.trimEnd('.', ',', ';', ':', '!', '?')
            val v = parse(url) ?: continue
            if (out.any { it.video.site == v.site && it.video.id == v.id }) continue
            out += Chip(v, url)
            if (out.size >= cap) break
        }
        return out
    }

    fun shortId(id: String, max: Int = 16): String = if (id.length <= max) id else id.take(max - 1) + "…"

    private fun pairs(raw: String?): Map<String, String> {
        if (raw.isNullOrEmpty()) return emptyMap()
        val out = LinkedHashMap<String, String>()
        for (p in raw.split('&')) {
            val k = decode(p.substringBefore('='))
            if (k.isNotEmpty() && k !in out) out[k] = decode(p.substringAfter('=', ""))
        }
        return out
    }

    private fun decode(s: String): String = runCatching { URLDecoder.decode(s.replace("+", "%2B"), "UTF-8") }.getOrDefault(s)
}
