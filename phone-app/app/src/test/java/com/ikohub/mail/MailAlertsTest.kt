package com.ikohub.mail

import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MailAlertsTest {
    private val now = Instant.parse("2026-12-18T20:00:00Z")
    private fun mail(id: Long, level: String?, hoursAgo: Long = 1) =
        MailItem(id, now - Duration.ofHours(hoursAgo), "School", "Housing", "Deposit", level, "Pay it.", LocalDate.of(2027, 1, 22), emptyList())
    private fun MailAlerts.Plan.ids() = post.map { it.id }

    @Test fun theFirstCheckOnlyRemembers() {
        val plan = MailAlerts.plan(listOf(mail(1, "urgent")), null, now)
        assertTrue(plan.post.isEmpty()); assertEquals(setOf(1L), plan.known)
    }

    @Test fun eachImportantEmailNotifiesOnceAndOldestFirst() {
        val items = listOf(mail(4, "important", 1), mail(3, "urgent", 2), mail(2, "info"), mail(5, null), mail(1, "urgent", 30))
        val plan = MailAlerts.plan(items, emptySet(), now)
        assertEquals("not info, unlabelled or older than a day", listOf(3L, 4L), plan.ids())
        assertTrue(MailAlerts.plan(items, plan.known, now).post.isEmpty())
        // Raised from important to urgent: already shown.
        assertTrue(MailAlerts.plan(listOf(mail(4, "urgent")), plan.known, now).post.isEmpty())
        // The label came after newer mail was shown.
        assertEquals(listOf(2L), MailAlerts.plan(listOf(mail(2, "important")) + items.take(2), plan.known, now).ids())
    }

    @Test fun theMemoryStaysSmallAndKeepsThePageJustRead() {
        val plan = MailAlerts.plan(listOf(mail(1, "urgent")), (1000L..1400L).toSet(), now)
        assertEquals(300, plan.known.size); assertTrue(1L in plan.known && 1400L in plan.known)
    }

    @Test fun textHasSubjectSummaryAndDeadline() {
        assertEquals("Deposit\nPay it.\nDeadline: 2027-01-22", MailAlerts.text(mail(1, "urgent")))
        assertEquals("Deposit", MailAlerts.text(mail(1, "urgent").copy(summary = "", deadline = null)))
    }
}
