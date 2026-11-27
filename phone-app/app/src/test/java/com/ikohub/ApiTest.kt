package com.ikohub

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ApiTest {
    private val config = HubConfig("https://hub.example/prefix/", "http://100.64.0.20:8791", "test-token")
    private val api = HubApi(config)

    @Test fun httpRequestKeepsPrefixAndEncodesIndividualSegments() {
        val request = api.request(config.hub, "api", "item", "a/b?雪").build()
        assertEquals("https://hub.example/prefix/api/item/a%2Fb%3F%E9%9B%AA", request.url.toString())
        assertEquals("Bearer test-token", request.header("Authorization"))
    }

    @Test fun streamUsesContractQualityParametersAndHeaderAuthentication() {
        val request = api.pc("control", "stream", query = mapOf("fps" to "12", "q" to "65", "w" to "1280")).build()
        assertEquals("/api/control/stream", request.url.encodedPath)
        assertEquals("12", request.url.queryParameter("fps"))
        assertEquals("65", request.url.queryParameter("q"))
        assertEquals("1280", request.url.queryParameter("w"))
        assertNull(request.url.queryParameter("token"))
        assertEquals("Bearer test-token", request.header("Authorization"))
    }

    @Test fun uploadNameUsesQueryEncodingAndDownloadNameUsesPathEncoding() {
        val name = "Photo & café + 3%.jpg"
        val upload = api.pc("files", query = mapOf("name" to name)).build()
        val download = api.pc("files", name).build()
        assertEquals(name, upload.url.queryParameter("name"))
        assertEquals(name, download.url.pathSegments.last())
        assertFalse(upload.url.encodedQuery!!.contains(" "))
        assertEquals("/api/files/Photo%20&%20caf%C3%A9%20+%203%25.jpg", download.url.encodedPath)
    }

    @Test fun invalidBaseOrTokenIsRejected() {
        for (url in listOf("ftp://example.org", "http://example.org", "http://100.128.0.1",
            "https://user:pass@example.org", "https://example.org/?q=1", "https://example.org/#frag")) {
            assertThrows(IllegalArgumentException::class.java) { baseUrl(url) }
        }
        assertEquals("fd7a:115c:a1e0::1", baseUrl("http://[fd7a:115c:a1e0::1]:1234").host)
        assertThrows(IllegalArgumentException::class.java) { HubApi(config.copy(token = "")).pc("health") }
        assertThrows(IllegalArgumentException::class.java) { HubApi(config.copy(token = "bad\ntoken")).pc("health") }
    }

    @Test fun pointerEventsUseProtocolCoordinatesAndButtonCodes() {
        val abs = JSONObject(InputEvent.abs(-0.5f, 1.5f))
        assertEquals("abs", abs.getString("t"))
        assertEquals(0.0, abs.getDouble("x"), 0.0)
        assertEquals(1.0, abs.getDouble("y"), 0.0)
        val rel = JSONObject(InputEvent.rel(-8, 9))
        assertEquals("rel", rel.getString("t"))
        assertEquals(-8, rel.getInt("dx"))
        assertEquals(9, rel.getInt("dy"))
        val scroll = JSONObject(InputEvent.scroll(2, -3))
        assertEquals("scroll", scroll.getString("t"))
        assertEquals(2, scroll.getInt("dx"))
        assertEquals(-3, scroll.getInt("dy"))
        assertEquals("r", JSONObject(InputEvent.click(MouseButton.Right)).getString("b"))
        assertEquals("down", JSONObject(InputEvent.down(MouseButton.Left)).getString("t"))
        assertEquals("up", JSONObject(InputEvent.up(MouseButton.Left)).getString("t"))
    }

    @Test fun keyboardEncodesOrderedModifiersAndPreservesUnicode() {
        val key = JSONObject(InputEvent.key("Tab", setOf(ModifierKey.Shift, ModifierKey.Ctrl)))
        assertEquals("key", key.getString("t"))
        assertEquals("Tab", key.getString("k"))
        assertEquals("""["ctrl","shift"]""", key.getJSONArray("mods").toString())
        val original = "hi \"😀\"\nგამარჯობა"
        val text = JSONObject(InputEvent.text(original))
        assertEquals("text", text.getString("t"))
        assertEquals(original, text.getString("s"))
    }

    @Test fun fileListDropsUnsafePathsAndKeepsLargeSizes() {
        val files = parseFiles("""[
            {"name":"café + 3%.jpg","size":2147483648,"mtime":1763314252},
            {"name":"../hidden","size":7},
            {"name":".."},
            {"name":"safe.bin","size":null,"futureField":true}
        ]""")
        assertEquals(listOf("café + 3%.jpg", "safe.bin"), files.map { it.name })
        assertEquals(2147483648L, files.first().size)
        assertEquals("1763314252", files.first().modified)
        assertNull(files.last().size)
    }
}
