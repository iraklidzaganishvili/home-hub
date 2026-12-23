package com.ikohub.mail

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.LinkAnnotation
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MailTriageTest {
    private val zone = ZoneId.of("America/New_York")
    private val now = Instant.parse("2026-12-21T21:18:00Z")
    private val today = LocalDate.of(2026, 12, 21)
    private fun mail(id: Long, daysAgo: Long, level: String?, due: String? = null) =
        MailItem(id, now.minusSeconds(daysAgo * 86_400 + id), "School", "s", "x$id", level, "", due?.let(LocalDate::parse), emptyList())

    @Test fun whatNeedsHim() {
        fun needs(daysAgo: Long, level: String?, due: String? = null) = mail(1, daysAgo, level, due).needsYou(today, zone)
        assertTrue(needs(0, "important")); assertTrue(needs(2, "urgent")); assertFalse(needs(3, "important"))
        assertTrue("an old email whose date is ahead", needs(40, "important", "2026-12-21"))
        assertFalse(needs(40, "important", "2026-12-20"))
        assertFalse("not labelled as important", needs(0, "info", "2026-12-22")); assertFalse(needs(0, null)); assertFalse(needs(0, "junk"))
    }

    /** Every email of the page is in the list exactly once (a repeated key crashes a lazy list), folded or not. */
    @Test fun nothingIsLostOrRepeated() {
        val page = MailPage(listOf(mail(1, 0, "important", "2026-12-24"), mail(2, 0, "urgent"), mail(3, 0, "junk"), mail(4, 1, null), mail(5, 5, "important", "2027-01-22"),
            mail(6, 9, "important"), mail(7, 9, "junk"), mail(8, 9, "junk")), null, now)
        fun ids(entries: List<MailEntry>) = entries.filterIsInstance<MailLine>().map { it.mail.id }.sorted()
        val strong = page.copy(items = page.items.filter { it.strong })
        assertEquals(listOf(1L, 2L, 5L), ids(triageEntries(strong, now, emptySet(), zone)))
        assertEquals(listOf(1L, 2L, 5L, 6L), ids(triageEntries(strong, now, setOf(EARLIER), zone)))
        val days = dayEntries(page, now, emptySet(), zone)
        assertEquals(listOf(1L, 2L, 4L, 5L, 6L), ids(days))
        val folds = days.filterIsInstance<MailFold>().map { it.id }.toSet()
        val open = dayEntries(page, now, folds, zone)
        assertEquals((1L..8L).toList(), ids(open)); assertEquals(open.size, open.map { it.key }.toSet().size)
    }

    /** The phone's clock just before midnight, the mail from just after it: still one "Today". */
    @Test fun mailFromTomorrowIsToday() {
        val late = Instant.parse("2026-12-22T04:59:30Z")
        val page = MailPage(listOf(mail(1, 0, "important").copy(at = late.plusSeconds(60)), mail(2, 0, "important")), null, late)
        for (entries in listOf(dayEntries(page, late, emptySet(), zone), triageEntries(page, late, emptySet(), zone)))
            assertEquals(listOf("Today"), entries.filterIsInstance<MailHeading>().map { it.title })
    }

    private fun blocks(body: String) = mailBlocks(body, Color.Red)
    private fun words(blocks: List<MailBlock>) = blocks.filterIsInstance<MailBlock.Words>().joinToString("|") { it.text.text }

    @Test fun historyIsFoldedAndNewTextIsNot() {
        val phone = blocks("See you tomorrow.\n\nOn Mar 2, 2026, at 1:05 PM, Sam <a@b.example> wrote:\n\nHi Alex,\n\nIs it on?")
        assertEquals("See you tomorrow.", words(phone)); assertFalse((phone.last() as MailBlock.Quote).open)
        val under = blocks("On Tue, Mar 3, 2026 at 9:00 AM Sam <a@b.example>\nwrote:\n\n> One\n> Two\n> Three\n\nMy answer is below.")
        assertEquals("My answer is below.", words(under))
        val outlook = blocks("Yes.\n\nFrom: Sam <a@b.example>\nSent: Wednesday, March 4, 2026 8:00 PM\nTo: Alex <e@b.example>\nSubject: Re: Date\n\nOld text")
        assertEquals("Yes.", words(outlook))
        val forward = blocks("---------- Forwarded message ---------\nFrom: X <x@y.example>\nDate: Thu, Dec 3, 2026\nSubject: Offer\nTo: <a@b.example>\n\nPlease sign it.")
        assertTrue("a forwarded email is the content", words(forward).endsWith("Please sign it."))
        val apple = blocks("Begin forwarded message:\n\n> From: X <x@y.example>\n> Date: 10 July 2025\n> To: a@b.example\n>\n> Your tickets")
        assertTrue((apple.last() as MailBlock.Quote).open)
    }

    @Test fun linksKeepTheirWholeAddress() {
        fun links(body: String) = (blocks(body).first() as MailBlock.Words).text.let { t -> t.getLinkAnnotations(0, t.length).map { t.text.substring(it.start, it.end) to (it.item as LinkAnnotation.Url).url } }
        val long = "https://www.jobs.example.com/a/very/long/path/that/goes/on/and/on?token=AbC%3D&x=1"
        assertEquals(listOf("jobs.example.com/a/very/long/path/that…" to long), links("Go to $long."))
        assertEquals(listOf("Apply now" to "https://x.example/a?b=1&c=2"), links("Apply now ( https://x.example/a?b=1&amp;c=2 )"))
        assertEquals(listOf("Map" to "https://m.example/1", "Site" to "https://m.example/2"), links("Map <https://m.example/1> Site <https://m.example/2>"))
    }

    @Test fun cutLinesAreJoined() {
        assertEquals("Please read the steps below before you begin, since the order in which you complete them counts.\nThanks,\nHousing",
            words(blocks("Please read the steps below before you begin, since the order in which\nyou complete them counts.\nThanks,\nHousing")))
    }
}
