package com.ikohub.claude

import java.io.IOException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** 1.10.1: `/api/cbox/usage` parsing, the pace / colour thresholds, context and cache math, the 404 path. */
@RunWith(RobolectricTestRunner::class)
@org.robolectric.annotation.Config(sdk = [35])
class CBoxUsageTest {
    private val full = """
        {"v":1,"now":1796071553.4,
         "account":{"profile":".claude-2","at":1796071486.1,
           "seven_day":{"pct":88,"resets_at":1796079600},"five_hour":null,
           "history":[[1796056888.5,82],[1796059741.8,83],"junk",[1]],
           "prev_weeks":[{"resets_at":1795474800,"pct":97},{"pct":5}],
           "rate":29.9,"shares":{"lap":29.2,"pc":34.9,"guest":23.9},"shares_at":1796071320.1,"reliable":true,"later":{"x":1}},
         "sessions":{
           "cb-57d151a8":{"at":1796071553.4,"model":"Opus 5.5","profile":".claude-2",
             "ctx":{"used":113429,"window":1000000,"target":200000},
             "cache":{"last_request_at":1796071550.9,"ttl":3600,"expires_at":1796075150.9},
             "cost":{"usd":1.31,"pts":0.044,"main_usd":1.31,"agent_usd":0,"agent_pts":0,"reset_now":false,"reset_past_usd":0,"reset_past_pts":0}},
           "pc-1":{"ctx":null,"cache":null,"cost":null},
           "pc-2":"garbage"}}
    """.trimIndent()

    @Test fun parsesTheContractExample() {
        val u = CBoxUsageJson.parse(full)
        assertEquals(1796071553.4, u.now, 1e-6)
        val a = u.account!!
        assertEquals(88.0, a.sevenDay!!.pct, 0.0)
        assertEquals(1796079600.0, a.sevenDay!!.resetsAt!!, 0.0)
        assertNull(a.fiveHour)
        assertEquals(2, a.history.size) // malformed rows dropped
        assertEquals(listOf(CBoxWeekEnd(1795474800.0, 97.0)), a.prevWeeks)
        assertEquals(listOf("pc", "lap", "guest"), a.shares.map { it.first }) // biggest first
        assertEquals(true, a.reliable)
        val d = u.sessions.getValue("cb-57d151a8")
        assertEquals(113429L, d.ctxUsed)
        assertEquals(200000L, d.ctxTarget)
        assertEquals(1796075150.9, d.cacheExpires!!, 1e-6)
        assertEquals(0.044, d.pts!!, 1e-9)
        assertFalse(d.resetNow)
        // A session with every block null parses to an empty diag; a non-object entry is skipped.
        assertNull(u.sessions.getValue("pc-1").ctx)
        assertNull(u.sessions.getValue("pc-1").cacheExpires)
        assertNull(spendWords(u.sessions.getValue("pc-1")))
        assertFalse("pc-2" in u.sessions)
    }

    @Test fun nullsEverywhereAreTolerated() {
        val u = CBoxUsageJson.parse("""{"v":1,"now":null,"account":null,"sessions":null}""")
        assertNull(u.account)
        assertTrue(u.sessions.isEmpty())
        assertEquals(0.0, u.now, 0.0)
        val a = CBoxUsageJson.parse("""{"account":{"seven_day":{"pct":null},"history":null,"shares":{"pc":"x"},"rate":"y"}}""").account!!
        assertNull(a.sevenDay)
        assertTrue(a.history.isEmpty())
        assertTrue(a.shares.isEmpty())
        assertNull(a.rate)
        // Mistyped blocks don't take the reply down.
        val s = CBoxUsageJson.parse("""{"sessions":{"cb-1":{"ctx":5,"cache":"x","cost":{"usd":"1"}}}}""").sessions.getValue("cb-1")
        assertNull(s.ctx); assertNull(s.usd)
        assertTrue(CBoxUsageJson.parse("{}").sessions.isEmpty())
    }

    @Test fun cacheExpiryFallsBackToLastRequestPlusTtl() {
        val d = CBoxUsageJson.parse("""{"sessions":{"x":{"cache":{"last_request_at":100,"ttl":300}}}}""").sessions.getValue("x")
        assertEquals(400.0, d.cacheExpires!!, 0.0)
        assertEquals(100.0, d.cacheLeft(300.0)!!, 0.0)
    }

    @Test fun paceAndColourThresholds() {
        val reset = 1_000_000.0
        assertEquals(0.5, weekElapsed(reset, reset - WEEK_SECS / 2), 1e-9)
        assertEquals(0.0, weekElapsed(reset, reset - WEEK_SECS - 10), 0.0)
        assertEquals(1.0, weekElapsed(reset, reset + 10), 0.0)
        assertEquals(UsageTone.Normal, weekTone(50.0, 45.0))
        assertEquals(UsageTone.Normal, weekTone(55.0, 45.0)) // exactly 10 ahead: not yet
        assertEquals(UsageTone.Amber, weekTone(56.0, 45.0)) // more than 10 points ahead of pace
        assertEquals(UsageTone.Amber, weekTone(80.0, 95.0))
        assertEquals(UsageTone.Red, weekTone(100.0, 99.0))
        assertEquals(UsageTone.Red, weekTone(130.0, null))
    }

    @Test fun newWeekHidesTheOldPercent() {
        val a = CBoxUsageAccount(sevenDay = CBoxUsageWindow(97.0, 1000.0), fiveHour = CBoxUsageWindow(40.0, 500.0))
        assertEquals(97.0, a.weekPct(999.0)!!, 0.0)
        assertTrue(a.isNewWeek(1001.0))
        assertNull(a.weekPct(1001.0))
        assertNotNull(a.fiveHourNow(400.0))
        assertNull(a.fiveHourNow(600.0))
        assertNull(CBoxUsageAccount().fiveHourNow(0.0))
    }

    @Test fun resetAndAgeWords() {
        val zone = java.time.ZoneId.of("UTC")
        assertEquals("resets in 2h 14m", resetWords(10_000.0 + 2 * 3600 + 14 * 60, 10_000.0, zone))
        // More than a day away: the weekday and time.
        assertTrue(resetWords(1796079600.0, 1796079600.0 - 3 * 86_400, zone).matches(Regex("resets \\w{3} \\d{1,2}:\\d{2}")))
        assertNull(readingAgeWords(1000.0, 1000.0 + 599))
        assertNotNull(readingAgeWords(1000.0, 1000.0 + 720))
        assertNull(readingAgeWords(null, 5000.0))
    }

    @Test fun contextLeftAndOverOnTheTargetScale() {
        val c = CBoxCtx(113_429, 200_000, 1_000_000)
        assertFalse(c.over)
        assertEquals(86_571L, c.left)
        assertEquals("87K", tokWords(c.left))
        assertEquals(UsageTone.Normal, c.tone)
        assertEquals(0.567, c.bar, 0.001)
        val over = CBoxCtx(212_000, 200_000, null)
        assertTrue(over.over)
        assertEquals(UsageTone.Red, over.tone)
        assertEquals(0.06, over.bar, 1e-9) // wraps past the target
        assertEquals(UsageTone.Strong, CBoxCtx(251_000, 200_000, null).tone)
        assertEquals(UsageTone.Red, CBoxCtx(250_000, 200_000, null).tone)
        assertEquals("1M", tokWords(1_000_000))
        assertEquals("1.2M", tokWords(1_200_000))
        assertEquals("512", tokWords(512))
        // The diag's ctx needs both numbers and a positive target.
        assertNull(CBoxDiag(ctxUsed = 5, ctxTarget = 0).ctx)
        assertNull(CBoxDiag(ctxUsed = null, ctxTarget = 200_000).ctx)
    }

    @Test fun cacheCountdown() {
        val d = CBoxDiag(cacheExpiresAt = 10_000.0, cacheTtl = 3600.0)
        assertEquals(UsageTone.Normal, cacheItem(d, 10_000.0 - 42 * 60 - 30)!!.tone)
        assertTrue(cacheItem(d, 10_000.0 - 42 * 60 - 30)!!.text.endsWith("42m"))
        assertTrue(cacheItem(d, 10_000.0 - 30)!!.text.endsWith("30s"))
        assertEquals(UsageTone.Red, cacheItem(d, 10_000.0)!!.tone)
        assertNull(cacheItem(CBoxDiag(), 0.0))
        assertEquals("1h", shortLeft(3600.0))
    }

    @Test fun weekItemOnlyFromNinety() {
        assertNull(weekItem(89.6))
        assertNull(weekItem(null))
        assertEquals(UsageTone.Amber, weekItem(96.0)!!.tone)
        assertEquals(UsageTone.Red, weekItem(100.0)!!.tone)
    }

    @Test fun spendAndResetHint() {
        assertEquals("<0.1%", pointsWords(0.044))
        assertEquals("1.3%", pointsWords(1.31))
        assertEquals("0%", pointsWords(0.0))
        assertNull(spendSplitWords(CBoxDiag(usd = 1.0, agentUsd = 0.0)))
        assertNotNull(spendSplitWords(CBoxDiag(usd = 1.0, pts = 2.0, agentUsd = 0.3, agentPts = 0.5)))
        assertNotNull(spendSplitWords(CBoxDiag(usd = 1.0, agentUsd = 0.3)))
        // No rate: the $ is the headline, nothing beside it.
        assertNull(spendWords(CBoxDiag(usd = 1.31))!!.second)
        assertNull(resetHintWords(CBoxDiag(resetNow = false, resetPastPts = 0.4)))
        assertNotNull(resetHintWords(CBoxDiag(resetNow = true)))
    }

    @Test fun stripUsesTheDiagAndFallsBackToLiveContext() {
        val s = CBoxSession("cb-1", model = "opus", effort = "high", state = CBoxState.Working,
            live = CBoxLive(phase = CBoxLive.Phase.Working, source = "hooks", contextPct = 62))
        val old = stripText(s, null, 1, null)
        assertTrue(old.meta.contains("ctx 62%"))
        val d = CBoxDiag(ctxUsed = 113_429, ctxTarget = 200_000, cacheExpiresAt = 5_000.0)
        val t = stripText(s, null, 1, null, diag = d, weekPct = 96.0, usageNow = 5_000.0 - 600)
        assertFalse(t.meta.contains("ctx 62%"))
        assertTrue(t.items.any { it.text.contains("87K") })
        assertTrue(t.items.any { it.text.startsWith("cache") })
        assertTrue(t.items.any { it.tone == UsageTone.Amber })
        assertEquals(t.agents, t.items.last().text)
        // An idle chat with numbers gets the slim strip; without them, nothing new.
        val idle = s.copy(state = CBoxState.Idle, live = null)
        assertTrue(cboxSlimStripVisible(idle, d))
        assertFalse(cboxSlimStripVisible(idle, null))
        assertFalse(cboxSlimStripVisible(s, d))
    }

    // ---- the model's poll ----

    private class Svc(var reply: () -> CBoxUsage) : CBoxService by unsupportedUsageSvc() {
        override suspend fun usage(): CBoxUsage = reply()
    }

    @Test fun usage404HidesTheFeatureAndStopsPolling() = runBlocking {
        val svc = Svc { CBoxUsage(now = 1_100.0, account = CBoxUsageAccount(sevenDay = CBoxUsageWindow(50.0, 2_000.0))) }
        val model = ClaudeBoxModel(svc, CoroutineScope(Dispatchers.Unconfined)) { 1_000.0 }
        assertTrue(model.refreshUsage())
        assertNotNull(model.ui.value.usage)
        assertEquals(100.0, model.ui.value.usageSkew, 1e-9) // PC clock 100 s ahead of the phone
        // A network error keeps the last reply and keeps polling.
        svc.reply = { throw IOException("timeout") }
        assertTrue(model.refreshUsage())
        assertNotNull(model.ui.value.usage)
        // An older pc-agent: 404 → nothing shows, the poll ends.
        svc.reply = { throw CBoxHttpException(404, "not_found", "Not found") }
        assertFalse(model.refreshUsage())
        assertNull(model.ui.value.usage)
    }

    @Test fun aServiceThatCantSpeakUsageEndsThePollQuietly() = runBlocking {
        val model = ClaudeBoxModel(unsupportedUsageSvc(), CoroutineScope(Dispatchers.Unconfined)) { 1_000.0 }
        assertFalse(model.refreshUsage())
        assertNull(model.ui.value.usage)
    }

    @Test fun usageRequestPath() {
        val http = CBoxHttp(com.ikohub.HubConfig("https://g.example", "https://pc.example", "t"))
        assertTrue(http.usageRequest().url.encodedPath.endsWith("/cbox/usage"))
    }
}

/** A CBoxService whose every call throws (tests override what they use). */
private fun unsupportedUsageSvc(): CBoxService = java.lang.reflect.Proxy.newProxyInstance(CBoxService::class.java.classLoader,
    arrayOf(CBoxService::class.java)) { _, m, _ -> throw UnsupportedOperationException(m.name) } as CBoxService
