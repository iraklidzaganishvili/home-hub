package com.ikohub.claude.viz

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VizPolicyTest {
    private val hash = "0123456789abcdef"

    @Test fun servesOnlyThePageAndAllowedLibs() {
        val r = { url: String -> VizPolicy.resolve(url, hash, VizPolicy.HTML_LIBS) }
        assertEquals(VizPolicy.Resource.Page, r("https://hubviz.invalid/page/$hash"))
        assertEquals(VizPolicy.Resource.Page, r("HTTPS://HUBVIZ.INVALID/page/$hash"))
        assertEquals(VizPolicy.Resource.Lib("viz/chart.umd.min.js"), r("https://hubviz.invalid/lib/chart.js"))
        assertEquals(VizPolicy.Resource.Lib("viz/d3.min.js"), r("https://hubviz.invalid/lib/d3.js"))
        // Mermaid is for our own diagram page only.
        assertNull(r("https://hubviz.invalid/lib/mermaid.js"))
        assertEquals(VizPolicy.Resource.Lib("viz/mermaid.min.js"),
            VizPolicy.resolve("https://hubviz.invalid/lib/mermaid.js", hash, VizPolicy.MERMAID_LIBS))
    }

    @Test fun refusesEverythingElse() {
        val denied = listOf(
            "https://example.com/x.js",
            "http://hubviz.invalid/lib/chart.js",
            "https://hubviz.invalid.evil.com/lib/chart.js",
            "https://evil.com/hubviz.invalid/lib/chart.js",
            "https://hubviz.invalid:8443/lib/chart.js",
            "https://user@hubviz.invalid/lib/chart.js",
            "https://hubviz.invalid/lib/chart.js?x=1",
            "https://hubviz.invalid/lib/../page/$hash",
            "https://hubviz.invalid/lib/%2e%2e/chart.js",
            "https://hubviz.invalid/lib/sub/chart.js",
            "https://hubviz.invalid/lib/",
            "https://hubviz.invalid/lib/.chart.js",
            "https://hubviz.invalid/lib/nope.js",
            "https://hubviz.invalid/page/ffffffffffffffff",
            "https://hubviz.invalid/font/x.ttf",
            "https://hubviz.invalid/",
            "hubviz://lib/chart.js",
            "file:///android_asset/viz/chart.umd.min.js",
            "content://com.ikohub/x",
            "data:text/html,hi",
            "javascript:alert(1)",
            "ws://hubviz.invalid/lib/chart.js",
            "https://192.168.1.1/",
            "not a url at all",
            "",
        )
        for (u in denied) assertNull(u, VizPolicy.resolve(u, hash, VizPolicy.HTML_LIBS))
    }

    @Test fun navigationAlwaysRefused() {
        for (u in listOf("https://hubviz.invalid/page/$hash", "https://example.com", "intent://x", "about:blank"))
            assertFalse(VizPolicy.allowsNavigation(u))
    }

    @Test fun heightClampAndDefaults() {
        assertEquals(120, VizPolicy.clampHeight(10))
        assertEquals(640, VizPolicy.clampHeight(5000))
        assertEquals(300, VizPolicy.clampHeight(300))
        assertEquals(240, VizPolicy.cardHeight("chart", null))
        assertEquals(320, VizPolicy.cardHeight("html", null))
        assertEquals(320, VizPolicy.cardHeight("mermaid", null))
        assertEquals(360, VizPolicy.cardHeight("html", 360))
        assertEquals(640, VizPolicy.cardHeight("html", 9999))
        assertEquals(120, VizPolicy.cardHeight("chart", -5))
        // Fence height beats the spec's own height; the spec's beats the default.
        assertEquals(400, VizPolicy.cardHeight("chart", 400, 280))
        assertEquals(280, VizPolicy.cardHeight("chart", null, 280))
        assertEquals(240, VizPolicy.cardHeight("CHART", null))
        // Unhinted mermaid shrinks to its diagram, never below 120 nor above the reserved frame.
        assertEquals(216, VizPolicy.mermaidFitHeight(320, 200))
        assertEquals(120, VizPolicy.mermaidFitHeight(320, 20))
        assertEquals(320, VizPolicy.mermaidFitHeight(320, 900))
    }

    @Test fun hubvizRewrite() {
        val html = """<script src="hubviz://lib/chart.js"></script><script src='HUBVIZ://lib/d3.js'></script>"""
        assertEquals(
            """<script src="https://hubviz.invalid/lib/chart.js"></script><script src='https://hubviz.invalid/lib/d3.js'></script>""",
            VizPolicy.rewriteLibs(html))
        assertEquals("no libs here", VizPolicy.rewriteLibs("no libs here"))
        val page = VizPolicy.htmlPage("<!DOCTYPE html><p>x</p><script src=\"hubviz://lib/d3.js\"></script>", VizTheme.warm)
        assertTrue(page.contains("https://hubviz.invalid/lib/d3.js"))
        assertFalse(page.contains("hubviz://"))
    }

    @Test fun shellPutsCspAndLockdownBeforeModelMarkup() {
        val page = VizPolicy.htmlPage("<script>fetch('https://x')</script>", VizTheme.warm)
        val csp = page.indexOf("Content-Security-Policy")
        val lock = page.indexOf("'RTCPeerConnection'")
        val model = page.indexOf("fetch('https://x')")
        assertTrue(csp in 0 until lock)
        assertTrue(lock < model)
        assertEquals(1, Regex("(?i)<!doctype").findAll(page).count())
        assertTrue(page.contains("--bg:${VizTheme.warm.bg}"))
        assertTrue(page.contains("--accent:${VizTheme.warm.accent}"))
        assertTrue(page.contains("--line:${VizTheme.warm.line}"))
    }

    @Test fun cspShape() {
        for (d in listOf("default-src 'none'", "connect-src 'none'", "frame-src 'none'", "worker-src 'none'",
            "form-action 'none'", "base-uri 'none'", "object-src 'none'", "script-src 'unsafe-inline' https://hubviz.invalid/lib/"))
            assertTrue(d, VizPolicy.CSP.contains(d))
        assertFalse(VizPolicy.CSP.contains("unsafe-eval"))
        assertFalse(VizPolicy.CSP.contains("*"))
        assertTrue(VizPolicy.SANDBOX_CSP.endsWith("; sandbox allow-scripts"))
        assertEquals(VizPolicy.SANDBOX_CSP, VizPolicy.headers(VizPolicy.Resource.Page, sandboxed = true)["Content-Security-Policy"])
        assertEquals(VizPolicy.CSP, VizPolicy.headers(VizPolicy.Resource.Page, sandboxed = false)["Content-Security-Policy"])
        assertEquals(VizPolicy.CSP, VizPolicy.headers(VizPolicy.Resource.Lib("viz/d3.min.js"), sandboxed = true)["Content-Security-Policy"])
    }

    @Test fun mermaidSourceIsData() {
        val page = VizPolicy.mermaidPage("graph TD\nA-->B\n</script><img src=x onerror=alert(1)>", VizTheme.warm)
        val start = page.indexOf("id=\"src\">")
        val end = page.indexOf("</script>", start)
        val data = page.substring(start + "id=\"src\">".length, end)
        assertFalse(data.contains("<"))
        assertTrue(data.startsWith("\"graph TD\\nA--\\u003eB"))
        assertTrue(page.contains("securityLevel:'strict'"))
    }

    @Test fun stripDoctype() {
        assertEquals("<p>x</p>", VizPolicy.stripDoctype("﻿  <!doctype html><p>x</p>"))
        assertEquals("<p>x</p>", VizPolicy.stripDoctype("<p>x</p>"))
    }

    @Test fun hashAndPreview() {
        assertEquals("cbf29ce484222325", VizPolicy.fnv(""))
        assertEquals("af63dc4c8601ec8c", VizPolicy.fnv("a"))
        val p = VizPolicy.sourcePreview("\n<div>\n\n  <b>x</b>   \n" + "y".repeat(100) + "\n4\n5\n6\n7\n")
        assertEquals(6, p.lines().size)
        assertEquals("<div>", p.lines()[0])
        assertEquals(80, p.lines()[2].length)
        assertTrue(p.lines()[2].endsWith("…"))
    }

    @Test fun pageState() {
        assertEquals(VizPolicy.State.Pending, VizPolicy.parseState(null))
        assertEquals(VizPolicy.State.Pending, VizPolicy.parseState("null"))
        assertEquals(VizPolicy.State.Pending, VizPolicy.parseState("\"pending\""))
        assertEquals(VizPolicy.State.Ok(), VizPolicy.parseState("\"ok\""))
        assertEquals(VizPolicy.State.Ok(300, 180), VizPolicy.parseState("\"ok:300x180\""))
        assertEquals(VizPolicy.State.Failed("Parse error on line 2"), VizPolicy.parseState("\"error: Parse error on line 2\""))
    }

    @Test fun onlyModelHtmlNeedsATap() {
        assertEquals(VizPolicy.Mode.Inline, VizPolicy.mode("chart"))
        assertEquals(VizPolicy.Mode.Inline, VizPolicy.mode("Chart"))
        assertEquals(VizPolicy.Mode.Inline, VizPolicy.mode("mermaid"))
        assertEquals(VizPolicy.Mode.TapToRun, VizPolicy.mode("html"))
        assertEquals(VizPolicy.Mode.TapToRun, VizPolicy.mode(" HTML "))
        for (lang in listOf("", "js", "svg", "htm", "xhtml", "chartjs", "text")) assertEquals(lang, VizPolicy.Mode.Code, VizPolicy.mode(lang))
        // Every visual lang the Markdown parser emits is drawn (inline or tap-to-run), never shown as code.
        for (lang in com.ikohub.claude.Markdown.visualLangs) assertTrue(lang, VizPolicy.mode(lang) != VizPolicy.Mode.Code)
    }

    @Test fun snapshotKeyAndLoadState() {
        assertNull(VizPolicy.snapshotKey(hash, 0, 300))
        assertNull(VizPolicy.snapshotKey(hash, 1080, 0))
        assertEquals("$hash@1080x880", VizPolicy.snapshotKey(hash, 1080, 880))
        assertTrue(VizPolicy.snapshotKey(hash, 1080, 880) != VizPolicy.snapshotKey(hash, 720, 880))
        assertTrue(VizPolicy.isLoaded("\"complete\""))
        assertFalse(VizPolicy.isLoaded("\"interactive\""))
        assertFalse(VizPolicy.isLoaded("\"loading\""))
        assertFalse(VizPolicy.isLoaded("null"))
        assertFalse(VizPolicy.isLoaded(null))
    }

    @Test fun slotCap() {
        val c = VizSlotCounter(2)
        assertTrue(c.tryAcquire())
        assertTrue(c.tryAcquire())
        assertFalse(c.tryAcquire())
        c.release()
        assertTrue(c.tryAcquire())
        c.release(); c.release(); c.release()
        assertEquals(0, c.live)
    }

    @Test fun themeHex() {
        assertEquals("#ffad77", VizTheme.hex(0xFFFFAD77.toInt()))
        assertEquals("#000000", VizTheme.hex(0xFF000000.toInt()))
        assertEquals(8, VizTheme.warm.palette.size)
    }

    @Test fun pagesUseTheAppFaceAndCodeStaysMonospace() {
        val css = VizPolicy.head(VizTheme.warm)
        val body = Regex("html,body\\{[^}]*font-family:([^;]*);").find(css)!!.groupValues[1]
        assertTrue(body, body.startsWith("Roboto") && body.endsWith("sans-serif"))
        assertFalse(body, body.contains("mono"))
        assertTrue(css.contains("code,pre,kbd,samp{font-family:ui-monospace"))
    }
}
