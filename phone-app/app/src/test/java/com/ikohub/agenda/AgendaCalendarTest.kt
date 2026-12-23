package com.ikohub.agenda

import java.time.LocalDate
import java.time.ZoneId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** What the dots say about a day, and what stands in its list: a day that wrongly looks free is an appointment missed. */
class AgendaCalendarTest {
    private val now = "2026-12-21T12:00:00"
    private fun day(text: String) = LocalDate.parse(text)
    private fun marks(vararg items: AgendaItem, at: String = now, zone: ZoneId = NEW_YORK) = agendaMarks(items.toList(), at(at), zone)
    private fun ids(on: String, vararg items: AgendaItem, zone: ZoneId = NEW_YORK) = dayItems(items.toList(), day(on), zone).map { it.id }
    private fun event(id: String, start: String, end: String, allDay: Boolean = false, repeats: Boolean = false) =
        item(id, at(start), todo = false).copy(end = at(end), allDay = allDay, day = day(start.take(10)), recurring = repeats)

    @Test fun anEventIsOnEveryDayItReachesAndMidnightIsNotOne() {
        val night = event("night", "2026-12-22T22:00:00", "2026-12-24T00:00:00")
        val party = event("party", "2026-12-22T20:00:00", "2026-12-23T02:00:00")
        val days = marks(night, party, event("off", "2026-12-22T09:00:00", "2026-12-22T10:00:00").copy(dropped = true)).days
        assertEquals(mapOf(day("2026-12-22") to DayMarks(events = 2), day("2026-12-23") to DayMarks(events = 2)), days)
        // The one from the evening before is first: it is already on when the day begins.
        assertEquals(listOf("party", "night", "early"), ids("2026-12-23", event("early", "2026-12-23T06:00:00", "2026-12-23T07:00:00"), night, party))
        assertEquals(emptyList<String>(), ids("2026-12-24", night, party))
    }

    @Test fun aRealDeadlineIsOnItsOwnDayToo() {
        val waiver = item("waiver", at("2026-12-23T22:30:00")).copy(hard = day("2027-01-31"))
        val tonight = item("tonight", at("2026-12-22T22:30:00")).copy(hard = day("2026-12-22"))
        val missed = item("missed", at("2026-12-10T22:30:00")).copy(hard = day("2026-12-18"))
        val ticked = item("ticked", at("2026-12-23T09:00:00")).copy(hard = day("2027-01-31"), done = true)
        assertEquals(mapOf(day("2026-12-23") to DayMarks(todos = 1), day("2027-01-31") to DayMarks(deadlines = 1), day("2026-12-22") to DayMarks(deadlines = 1),
            day("2026-12-10") to DayMarks(late = 1), day("2026-12-18") to DayMarks(deadlines = 1)), marks(waiver, tonight, missed, ticked).days)
        val lunch = event("lunch", "2027-01-31T08:00:00", "2027-01-31T09:00:00")
        assertEquals(listOf("waiver", "ticked", "lunch").toSet(), ids("2027-01-31", lunch, waiver, tonight, ticked).toSet())
        assertEquals("the day's own by the clock, after the deadlines", "lunch", ids("2027-01-31", lunch, waiver, tonight, ticked).last())
        assertEquals("a ticked one stays", listOf("ticked", "waiver"), ids("2026-12-23", waiver, tonight, ticked))
    }

    @Test fun lateGoesByTheClock() {
        val pay = item("pay", at("2026-12-21T15:00:00"))
        assertEquals(DayMarks(todos = 1), marks(pay).days[day("2026-12-21")])
        assertEquals(DayMarks(late = 1), marks(pay, at = "2026-12-21T15:01:00").days[day("2026-12-21")])
    }

    @Test fun anAllDayItemKeepsItsDatesWhereverThePhoneIs() {
        val holiday = event("holiday", "2026-12-25T00:00:00", "2026-12-26T00:00:00", allDay = true)
        val trip = event("trip", "2026-12-28T00:00:00", "2026-12-31T00:00:00", allDay = true)
        val form = item("form", at("2026-12-24T00:00:00")).copy(allDay = true, day = day("2026-12-24"))
        for (zone in listOf("America/New_York", "Asia/Dubai", "America/Los_Angeles", "Pacific/Auckland").map(ZoneId::of)) {
            assertEquals("$zone", listOf("2026-12-24", "2026-12-25", "2026-12-28", "2026-12-29", "2026-12-30").map(::day).toSet(),
                marks(holiday, trip, form, zone = zone).days.keys)
            assertEquals("$zone", listOf("trip"), ids("2026-12-30", holiday, trip, form, zone = zone))
            assertEquals("$zone", "until Wed, Dec 30", untilText(trip, zone))
            assertNull("$zone", untilText(holiday, zone))
        }
    }

    @Test fun theWeeksTheClocksChangeHaveSevenDays() {
        // Clocks go forward on Sunday, Mar 14, 2027 (23 hours) and back on Sunday, Nov 7, 2027 (25 hours).
        for (sunday in listOf("2027-03-14", "2027-11-07").map(::day)) {
            val next = sunday.plusDays(1)
            val whole = event("whole", "${sunday}T00:00:00", "${next}T00:00:00", allDay = true)
            val weekend = event("weekend", "${sunday.minusDays(1)}T00:00:00", "${next}T00:00:00", allDay = true)
            val late = event("late", "${sunday}T23:00:00", "${next}T00:00:00")
            val days = marks(whole, weekend, late, item("todo", at("${sunday}T23:59:00")), item("monday", at("${next}T00:00:00"))).days
            assertEquals(mapOf(sunday.minusDays(1) to DayMarks(events = 1), sunday to DayMarks(events = 3, todos = 1), next to DayMarks(todos = 1)), days)
            assertEquals(sunday.minusDays(6), sunday.monday()); assertEquals(next, next.monday())
        }
    }

    @Test fun aDayBeyondTheClassesSaysSo() {
        val dentist = event("dentist", "2027-03-01T09:00:00", "2027-03-01T10:00:00")
        assertNull("nothing repeats, so nothing is missing", marks(dentist).repeatsNote(day("2027-03-01"), day("2027-03-31")))
        val with = marks(dentist, event("class", "2027-01-19T08:00:00", "2027-01-19T09:40:00", repeats = true))
        assertNull(with.repeatsNote(day("2027-02-19"), day("2027-02-19")))
        assertTrue("Feb 19" in with.repeatsNote(day("2027-02-20"), day("2027-02-20")).orEmpty())
        assertTrue("Feb 19" in with.repeatsNote(day("2027-02-01"), day("2027-02-28")).orEmpty())
        // A list from two weeks ago reached two weeks less far.
        val old = agendaMarks(listOf(event("class", "2027-01-19T08:00:00", "2027-01-19T09:40:00", repeats = true)), at(now), NEW_YORK, at("2026-12-07T12:00:00"))
        assertTrue("Feb 5" in old.repeatsNote(day("2027-02-06"), day("2027-02-06")).orEmpty())
    }

    @Test fun everyRowOfADayHasItsOwnKeyAndATickedOneCanBeTakenBack() {
        val both = item("both", at("2026-12-23T22:30:00")).copy(hard = day("2026-12-23"))
        val done = item("done", at("2026-12-23T09:00:00")).copy(done = true)
        val items = dayItems(listOf(both, done, event("a", "2026-12-23T09:00:00", "2026-12-23T10:00:00")), day("2026-12-23"), NEW_YORK)
        val rows = dayRows(items, day("2026-12-23"), at(now), NEW_YORK, emptySet())
        assertEquals(3, rows.map(AgendaRow::key).toSet().size)
        assertEquals(mapOf("both" to false, "done" to true), rows.filterIsInstance<TodoRow>().associate { it.id to it.ticked })
    }
}
