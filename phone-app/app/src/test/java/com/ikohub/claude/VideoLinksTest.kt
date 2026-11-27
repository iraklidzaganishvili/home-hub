package com.ikohub.claude

import com.ikohub.claude.VideoLinks.Video
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.json.JSONObject
import org.junit.Test

/**
 * Shared vectors (contract §4): the reference app's UI kit VideoLinksTests.swift should carry the same table. Each row: URL → (site, id,
 * seconds) or null. Sites: YouTube, Vimeo, Twitch, TikTok, Video (a direct .mp4/.webm/.mov/.m4v over https).
 */
class VideoLinksTest {
    private val id = "dQw4w9WgXcQ"

    private val vectors: List<Pair<String, Video?>> = listOf(
        // YouTube shapes
        "https://www.youtube.com/watch?v=$id" to Video("YouTube", id),
        "https://youtube.com/watch?v=$id&t=754" to Video("YouTube", id, 754),
        "https://www.youtube.com/watch?v=$id&t=754s" to Video("YouTube", id, 754),
        "https://www.youtube.com/watch?t=12m34s&v=$id" to Video("YouTube", id, 754),
        "https://www.youtube.com/watch?v=$id&t=1h2m3s" to Video("YouTube", id, 3723),
        "https://www.youtube.com/watch?v=$id&start=90" to Video("YouTube", id, 90),
        "https://www.youtube.com/watch?v=$id#t=754s" to Video("YouTube", id, 754),
        "https://www.youtube.com/watch?v=$id#t=12m34s" to Video("YouTube", id, 754),
        "https://www.youtube.com/watch?v=$id&t=754.5" to Video("YouTube", id, 754),
        "https://youtu.be/$id" to Video("YouTube", id),
        "https://youtu.be/$id?t=42" to Video("YouTube", id, 42),
        "https://www.youtube.com/shorts/$id" to Video("YouTube", id),
        "https://www.youtube.com/live/$id?t=10" to Video("YouTube", id, 10),
        "https://m.youtube.com/watch?v=$id&t=5" to Video("YouTube", id, 5),
        "https://music.youtube.com/watch?v=$id" to Video("YouTube", id),
        "http://WWW.YouTube.com/watch?v=$id" to Video("YouTube", id),
        "https://www.youtube.com./watch?v=$id" to Video("YouTube", id),
        "https://www.youtube.com/watch?v=$id&t=0" to Video("YouTube", id, 0),
        "https://www.youtube.com/watch?v=$id&t=soon" to Video("YouTube", id, null),
        // Others
        "https://vimeo.com/76979871" to Video("Vimeo", "76979871"),
        "https://vimeo.com/76979871#t=30s" to Video("Vimeo", "76979871", 30),
        "https://www.twitch.tv/videos/1234567890?t=1h2m3s" to Video("Twitch", "1234567890", 3723),
        "https://www.tiktok.com/@some.user/video/7234567890123456789" to Video("TikTok", "7234567890123456789"),
        "https://cdn.example.com/media/clip.mp4" to Video("Video", "clip.mp4"),
        "https://cdn.example.com/a/b/Talk.WEBM#t=75" to Video("Video", "Talk.WEBM", 75),
        "https://x.y/v.mov?t=3" to Video("Video", "v.mov", 3),
        "https://x.y/v.m4v" to Video("Video", "v.m4v"),
        // Not videos / look-alikes
        "https://www.youtube.com/" to null,
        "https://www.youtube.com/watch" to null,
        "https://www.youtube.com/watch?v=short" to null,
        "https://www.youtube.com/channel/UC123" to null,
        "https://youtube.com.evil.com/watch?v=$id" to null,
        "https://evilyoutube.com/watch?v=$id" to null,
        "https://youtube.co/watch?v=$id" to null,
        "https://youtu.be.evil.com/$id" to null,
        "https://www.youtube.com@evil.com/watch?v=$id" to null,
        "https://user@www.youtube.com/watch?v=$id" to null,
        "https://www.youtube.com:8443/watch?v=$id" to null,
        "javascript://www.youtube.com/watch?v=$id" to null,
        "ftp://youtu.be/$id" to null,
        "https://vimeo.com/channels/staffpicks" to null,
        "https://vimeo.com.evil.com/76979871" to null,
        "https://twitch.tv/somestreamer" to null,
        "https://www.tiktok.com/@u/photo/7234567890123456789" to null,
        "http://cdn.example.com/clip.mp4" to null,
        "https://cdn.example.com/clip.mp4.html" to null,
        "https://cdn.example.com/clip.mkv" to null,
        "not a url" to null,
        "" to null,
    )

    @Test
    fun sharedVectors() {
        for ((url, want) in vectors) assertEquals(url, want, VideoLinks.parse(url))
    }

    /** All of slice H's shared vectors (iOS passes the same file): parse, labels, pills. */
    @Test
    fun sharedJsonVectors() {
        val root = JSONObject(VIDEO_LINKS_VECTORS_JSON)
        val vs = root.getJSONArray("vectors")
        val ls = root.getJSONArray("labels")
        val ps = root.getJSONArray("pills")
        assertEquals(111, vs.length())
        assertEquals(12, ls.length())
        assertEquals(12, ps.length())
        for (i in 0 until vs.length()) {
            val v = vs.getJSONObject(i)
            val url = v.getString("url")
            val want = if (v.isNull("site")) null
                else Video(v.getString("site"), v.getString("id"), if (v.isNull("seconds")) null else v.getInt("seconds"))
            assertEquals(url, want, VideoLinks.parse(url))
        }
        for (i in 0 until ls.length()) {
            val l = ls.getJSONObject(i)
            assertEquals(l.getString("label"), VideoLinks.label(l.getInt("seconds")))
        }
        for (i in 0 until ps.length()) {
            val p = ps.getJSONObject(i)
            assertEquals(p.getString("text"), p.getString("pill"), VideoLinks.pillText(p.getString("text"), p.getInt("seconds")))
        }
    }

    @Test
    fun decidedRules() {
        // a. userinfo / explicit non-default port rejected; explicit default port fine
        assertNull(VideoLinks.parse("https://u:p@youtu.be/$id"))
        assertNull(VideoLinks.parse("http://www.youtube.com:443/watch?v=$id"))
        assertEquals(Video("YouTube", id), VideoLinks.parse("https://www.youtube.com:443/watch?v=$id"))
        // b. www.youtu.be, Vimeo unlisted
        assertEquals(Video("YouTube", id, 42), VideoLinks.parse("https://www.youtu.be/$id?t=42"))
        assertEquals(Video("Vimeo", "76979871", 45), VideoLinks.parse("https://vimeo.com/76979871/8272103f6e#t=45"))
        assertNull(VideoLinks.parse("https://vimeo.com/76979871/not-a-hash"))
        // c/d. first valid time wins; over 100 h is invalid and falls through
        assertEquals(10, VideoLinks.parse("https://youtu.be/$id?t=abc&start=10")?.seconds)
        assertEquals(30, VideoLinks.parse("https://youtu.be/$id?t=abc&start=xyz#t=30s")?.seconds)
        assertEquals(5, VideoLinks.parse("https://youtu.be/$id?t=360001&start=5")?.seconds)
        assertEquals(360000, VideoLinks.parse("https://youtu.be/$id?t=100h")?.seconds)
        assertNull(VideoLinks.parse("https://youtu.be/$id?t=100h1s")?.seconds)
        // f. unlisted Vimeo chip opens the original URL, dedupes with the public one, shows no time
        val chips = VideoLinks.chips("https://vimeo.com/76979871/8272103f6e#t=45 https://vimeo.com/76979871")
        assertEquals(1, chips.size)
        assertEquals("https://vimeo.com/76979871/8272103f6e#t=45", chips[0].url)
        assertEquals("▶ Vimeo · 76979871", chips[0].label)
    }

    @Test
    fun seconds() {
        assertEquals(754, VideoLinks.seconds("754"))
        assertEquals(754, VideoLinks.seconds("754s"))
        assertEquals(754, VideoLinks.seconds("12m34s"))
        assertEquals(720, VideoLinks.seconds("12m"))
        assertEquals(3600, VideoLinks.seconds("1h"))
        assertEquals(3723, VideoLinks.seconds("1H2M3S"))
        assertNull(VideoLinks.seconds("s"))
        assertNull(VideoLinks.seconds("12:34"))
        assertNull(VideoLinks.seconds("-5"))
        assertNull(VideoLinks.seconds("99999999999"))
        assertNull(VideoLinks.seconds(""))
    }

    @Test
    fun labels() {
        assertEquals("0:00", VideoLinks.label(0))
        assertEquals("0:05", VideoLinks.label(5))
        assertEquals("12:34", VideoLinks.label(754))
        assertEquals("59:59", VideoLinks.label(3599))
        assertEquals("1:00:00", VideoLinks.label(3600))
        assertEquals("1:02:03", VideoLinks.label(3723))
        assertEquals("0:00", VideoLinks.label(-3))
    }

    @Test
    fun pills() {
        val url = "https://www.youtube.com/watch?v=$id&t=754s"
        assertEquals("▶ 12:34", VideoLinks.pill("12:34", url))
        assertEquals("▶ 12:34 · the chorus", VideoLinks.pill("the chorus", url))
        assertEquals("▶ 12:34", VideoLinks.pill(url, url)) // bare URL as link text
        assertEquals("▶ 12:34", VideoLinks.pill("", url))
        assertEquals("▶ 123:45", VideoLinks.pill("123:45", url))
        assertEquals("▶ 12:34 · 1234:56", VideoLinks.pill("1234:56", url))
        assertEquals("▶ 1:02:03", VideoLinks.pill("1:02:03", url))
        assertNull(VideoLinks.pill("video", "https://www.youtube.com/watch?v=$id"))
        assertNull(VideoLinks.pill("12:34", "https://example.com/?t=754"))
    }

    @Test
    fun chipsDedupeAndCap() {
        val text = """
            watch https://youtu.be/$id and https://www.youtube.com/watch?v=$id&t=5 (same video),
            https://vimeo.com/76979871. also https://example.com/page and
            https://www.twitch.tv/videos/1, https://www.tiktok.com/@u/video/2!
            https://x.y/clip.mp4
        """.trimIndent()
        val chips = VideoLinks.chips(text)
        assertEquals(listOf("YouTube" to id, "Vimeo" to "76979871", "Twitch" to "1", "TikTok" to "2"),
            chips.map { it.video.site to it.video.id })
        assertEquals("https://youtu.be/$id", chips[0].url)
        assertEquals("https://vimeo.com/76979871", chips[1].url)
        assertEquals("▶ YouTube · $id", chips[0].label)
        assertEquals(1, VideoLinks.chips(text, cap = 1).size)
        assertEquals(emptyList<VideoLinks.Chip>(), VideoLinks.chips("no links here https://example.com"))
        assertEquals("▶ Video · a_very_long_fil…", VideoLinks.Chip(Video("Video", "a_very_long_file_name.mp4"), "u").label)
    }
}
