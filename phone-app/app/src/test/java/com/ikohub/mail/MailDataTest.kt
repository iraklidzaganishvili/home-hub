package com.ikohub.mail

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MailDataTest {
    private fun mail(id: Long, minute: Int) = MailItem(id, Instant.parse("2026-12-18T10:%02d:00Z".format(minute)), "School", "s", "x", null, "", null, emptyList())
    private fun page(vararg ids: Int, next: String? = null) = MailPage(ids.map { mail(it.toLong(), it) }, next, null)
    private fun MailPage.ids() = items.map { it.id.toInt() }

    @Test fun parsesAPage() {
        val page = parseMailPage("""{"mail":[{"id":7,"received_at":"2026-12-18T20:40:00Z","mailbox":"School","sender":"\"Housing, School\" <h@school.example>","subject":null,
            "level":"important","summary":"Pay it. [Open **form**](https://x.y/z)","deadline":"2027-01-22","attachments":["a.pdf"],"snippet":"s"},
            {"id":8,"received_at":"bad"},{"id":9,"received_at":"2026-12-18T20:00:00Z","sender":null,"level":null,"summary":null,"snippet":"Hello\n there","deadline":null}],
            "next":"2026-12-18T20:00:00Z,9","last_ok":"2026-12-18T20:41:00Z","last_error":null}""")
        assertEquals(listOf(7L, 9L), page.items.map { it.id })
        val first = page.items[0]
        assertEquals(listOf("Housing, School", "(no subject)", "Pay it. Open form"), listOf(first.sender, first.subject, first.summary))
        assertEquals(LocalDate.of(2027, 1, 22), first.deadline); assertEquals(listOf("a.pdf"), first.files)
        assertEquals(listOf("Unknown sender", "Hello there", null), page.items[1].let { listOf(it.sender, it.summary, it.level) })
        assertEquals("2026-12-18T20:00:00Z,9", page.next)
        assertEquals("a@b.c", senderName("<a@b.c>")); assertEquals("a@b.c", senderName("a@b.c"))
    }

    @Test fun refreshKeepsOlderPages() {
        val shown = appended(page(9, 8, 7, next = "a"), page(6, 5, 4, next = "b"))
        assertEquals(listOf(9, 8, 7, 6, 5, 4), shown.ids())
        val after = refreshed(shown, page(10, 9, 8, next = "c"))
        assertEquals(listOf(10, 9, 8, 7, 6, 5, 4), after.ids()); assertEquals("b", after.next)
    }

    @Test fun refreshStartsOverWhenAPageIsMissingBetween() {
        val after = refreshed(page(9, 8, 7, next = "a"), page(40, 39, 38, next = "z"))
        assertEquals(listOf(40, 39, 38), after.ids()); assertEquals("z", after.next)
        assertEquals(emptyList<Int>(), refreshed(page(9), page()).ids())
    }

    @Test fun times() {
        val zone = ZoneId.of("America/New_York"); val now = Instant.parse("2026-12-19T03:00:00Z")
        fun at(t: String) = mailTime(Instant.parse(t), now, zone)
        assertEquals(listOf("3:40 PM", "Yesterday", "Dec 1", "Dec 31, 2025"),
            listOf(at("2026-12-18T20:40:00Z"), at("2026-12-18T04:00:00Z"), at("2026-12-01T17:00:00Z"), at("2025-12-31T17:00:00Z")))
    }

    @Test fun warnsWhenGmailIsNotChecked() {
        val now = Instant.parse("2026-12-18T12:00:00Z")
        assertNull(staleNotice(null, now)); assertNull(staleNotice(now.minusSeconds(300), now))
        assertTrue(staleNotice(now.minusSeconds(900), now)!!.contains("15 min")); assertTrue(staleNotice(now.minusSeconds(3 * 3600), now)!!.contains("3 h"))
    }
}
