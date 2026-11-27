package com.ikohub.claude

import androidx.compose.ui.unit.dp
import java.time.LocalDateTime
import java.time.ZoneId
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** 1.9.1 (user): each round of the chat is set apart, with its time, so he can see where Claude's last reply starts. */
class CBoxRoundsTest {
    private fun u(id: String) = CBoxMessage(id, role = CBoxMessage.Role.User, text = id)
    private fun a(id: String) = CBoxMessage(id, role = CBoxMessage.Role.Assistant, text = id)

    @Test
    fun aRoundStartsAtIkosMessageAfterClaudesReply() {
        val chat = listOf(u("u1"), a("a1"), u("u2"), a("a2"), a("a3"), u("u3"), u("u4"), a("a4"))
        assertEquals("the first message and the second of a queued run get none", setOf("u2", "u3"), cboxRoundStarts(chat))
    }

    @Test
    fun theFirstLoadedMessageIsARoundWhenOlderOnesAreHidden() {
        assertEquals(setOf("u1"), cboxRoundStarts(listOf(u("u1"), a("a1")), hasMore = true))
        assertEquals(emptySet<String>(), cboxRoundStarts(listOf(a("a0"), a("a1"))))
        assertEquals(emptySet<String>(), cboxRoundStarts(emptyList()))
    }

    private val zone = ZoneId.of("America/New_York")
    private fun at(y: Int, mo: Int, d: Int, h: Int, mi: Int, z: ZoneId = zone) =
        LocalDateTime.of(y, mo, d, h, mi).atZone(z).toEpochSecond().toDouble()
    private fun day(now: Double, is24: Boolean = true, z: ZoneId = zone) = CBoxDay.of((now * 1000).toLong(), z, is24, Locale.US)

    @Test
    fun theLabelSaysTodayYesterdayOrTheDate() {
        val d = day(at(2026, 11, 23, 10, 30))
        assertEquals("10:19", roundTimeLabel(at(2026, 11, 23, 10, 19), d))
        assertEquals("00:05", roundTimeLabel(at(2026, 11, 23, 0, 5), d))
        assertEquals("Yesterday 22:40", roundTimeLabel(at(2026, 11, 22, 22, 40), d))
        assertEquals("Nov 21 22:40", roundTimeLabel(at(2026, 11, 21, 22, 40), d))
        assertEquals("Dec 30, 2025 09:00", roundTimeLabel(at(2025, 12, 30, 9, 0), d))
    }

    @Test
    fun aTwelveHourPhoneGetsAmPm() {
        val d = day(at(2026, 11, 23, 23, 0), is24 = false)
        assertEquals("10:40 PM", roundTimeLabel(at(2026, 11, 23, 22, 40), d))
        assertEquals("Yesterday 9:05 AM", roundTimeLabel(at(2026, 11, 22, 9, 5), d))
    }

    /** Review P3: the date and the time come from the same zone (a message at 23:30 NY is "Yesterday" in Tbilisi's terms only by its own zone). */
    @Test
    fun dateAndTimeUseOneZone() {
        val tbilisi = ZoneId.of("Asia/Tbilisi")
        val d = day(at(2026, 11, 23, 12, 0, tbilisi), z = tbilisi)
        // 22:40 in Tbilisi on the 22nd.
        assertEquals("Yesterday 22:40", roundTimeLabel(at(2026, 11, 22, 22, 40, tbilisi), d))
        // 23:30 New York on the 22nd = 08:30 on the 23rd in Tbilisi: today.
        assertEquals("08:30", roundTimeLabel(at(2026, 11, 22, 23, 30), d))
    }

    @Test
    fun badTimesMeanNoLabel() {
        val d = day(at(2026, 11, 23, 10, 30))
        for (t in listOf(0.0, -5.0, Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY, 1e13, 9e18))
            assertNull("$t", roundTimeLabel(t, d))
    }

    @Test
    fun nextMidnightIsLocalAndDstAware() {
        val now = (at(2026, 11, 23, 23, 59) * 1000).toLong()
        assertEquals(60_000L, millisToNextMidnight(now, zone))
        // 2026-03-08 is a 23-hour day in New York.
        val dst = (at(2026, 3, 8, 0, 0) * 1000).toLong()
        assertEquals(23L * 3_600_000, millisToNextMidnight(dst, zone))
    }

    @Test
    fun theRowMovesShowOnPcFirstThenTheTree() {
        val all = listOf(TopKey.Back, TopKey.Tree, TopKey.Show, TopKey.Interrupt, TopKey.More)
        assertEquals(emptySet<TopKey>(), topRowOverflow(600.dp, 0.dp, all))
        // 360 dp, no chip: 360 - 8 - 5×48 = 112 < 136 → Show moves (160).
        assertEquals(setOf(TopKey.Show), topRowOverflow(360.dp, 0.dp, all))
        // A 90 dp offline chip as well: Show, Tree and Back move (360 - 90 - 8 - 96 = 166).
        assertEquals(setOf(TopKey.Show, TopKey.Tree, TopKey.Back), topRowOverflow(360.dp, 90.dp, all))
        // Interrupt and ⋮ never move, even when nothing fits.
        assertEquals(setOf(TopKey.Show, TopKey.Tree, TopKey.Back), topRowOverflow(100.dp, 0.dp, all))
        assertEquals(setOf(TopKey.Tree), topRowOverflow(200.dp, 0.dp, listOf(TopKey.Tree, TopKey.More)))
    }
}
