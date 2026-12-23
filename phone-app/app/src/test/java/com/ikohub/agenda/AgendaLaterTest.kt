package com.ikohub.agenda

import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Where a tap puts something on the calendar, and what the list says is due. */
class AgendaLaterTest {
    private fun later(item: AgendaItem, now: String, zone: ZoneId = NEW_YORK) = laterChoices(item, at(now), zone).associate { it.label to it.start }

    @Test fun laterKeepsTheClockTimeAndTonightIsTheEvening() {
        val pay = item("pay", at("2026-12-18T09:15:00"))
        assertEquals(mapOf("Tonight" to at("2026-12-21T22:30:00"), "Tomorrow" to at("2026-12-22T09:15:00"), "Sunday" to at("2026-12-27T09:15:00")),
            later(pay, "2026-12-21T12:00:00"))
        // At 10:30 PM tonight is over; just after midnight it is the coming evening, and tomorrow the next date.
        assertEquals(setOf("Tomorrow", "Sunday"), later(pay, "2026-12-21T22:30:00").keys)
        assertEquals(at("2026-12-22T22:30:00"), later(pay, "2026-12-22T00:05:00")["Tonight"])
        assertEquals(at("2026-12-23T09:15:00"), later(pay, "2026-12-22T00:05:00")["Tomorrow"])
        assertEquals(at("2027-01-01T00:00:00"), later(item("a", at("2026-12-30T00:00:00")), "2026-12-31T23:59:00")["Tomorrow"])
    }

    @Test fun sundayIsNeverTodayNorASecondTomorrow() {
        val pay = item("pay", at("2026-12-18T09:15:00"))
        assertEquals(at("2027-01-03T09:15:00"), later(pay, "2026-12-27T08:00:00")["Next Sunday"])
        assertEquals(setOf("Tonight", "Tomorrow"), later(pay, "2026-12-26T08:00:00").keys)
    }

    @Test fun aChoiceThatWouldChangeNothingIsNotOffered() {
        assertFalse("Tonight" in later(item("a", at("2026-12-21T22:30:00")), "2026-12-21T12:00:00"))
        assertFalse("Tomorrow" in later(item("a", at("2026-12-22T08:00:00")), "2026-12-21T12:00:00"))
        assertFalse("Tonight" in later(item("a", at("2026-12-22T08:00:00"), todo = false), "2026-12-21T12:00:00"))
    }

    @Test fun aClockChangeKeepsTheWallClock() {
        // Clocks go forward on Sunday, Mar 14, 2027 and back on Sunday, Nov 7, 2027.
        val spring = later(item("a", at("2027-03-10T22:30:00")), "2027-03-13T12:00:00")
        assertEquals(at("2027-03-14T22:30:00"), spring["Tomorrow"])
        assertEquals(at("2027-03-13T22:30:00") + 23 * HOUR, spring["Tomorrow"])
        assertEquals(at("2027-11-06T09:00:00") + 25 * HOUR, later(item("a", at("2027-11-05T09:00:00")), "2027-11-06T12:00:00")["Tomorrow"])
        // 2:30 AM does not exist that night: the same moment an hour later by the clock, not the day before or after.
        assertEquals(at("2027-03-14T03:30:00"), later(item("a", at("2027-03-10T02:30:00")), "2027-03-13T12:00:00")["Tomorrow"])
    }

    @Test fun anAllDayItemMovesByTheCalendarsDateWhereverThePhoneIs() {
        val trip = item("a", at("2026-12-22T00:00:00")).copy(allDay = true)
        for (zone in listOf("America/New_York", "Asia/Dubai", "America/Los_Angeles")) {
            val choices = later(trip, "2026-12-21T12:00:00", ZoneId.of(zone))
            assertEquals(zone, mapOf("Today" to at("2026-12-21T00:00:00"), "Sunday" to at("2026-12-27T00:00:00")), choices)
        }
    }

    @Test fun onlyADayAfterTheRealDeadlineIsPastIt() {
        val waiver = item("a", at("2027-01-15T22:30:00")).copy(hard = LocalDate.of(2027, 1, 31))
        assertFalse(waiver.passesDeadline(LocalDate.of(2027, 1, 31)))
        assertTrue(waiver.passesDeadline(LocalDate.of(2027, 2, 1)))
        assertFalse(item("b", 0).passesDeadline(LocalDate.of(2030, 1, 1)))
    }

    @Test fun anEventThatEndsBeforeItStartsEndsTheNextDay() {
        val day = LocalDate.of(2026, 12, 21)
        assertEquals(at("2026-12-21T14:00:00"), endOf(day, LocalTime.of(13, 0), LocalTime.of(14, 0), NEW_YORK))
        assertEquals(at("2026-12-22T00:30:00"), endOf(day, LocalTime.of(23, 30), LocalTime.of(0, 30), NEW_YORK))
    }

    @Test fun remindersAlreadyPastAreLeftOut() {
        val now = at("2026-12-21T12:00:00")
        assertEquals(listOf(1440, 120), defaultRemind(true, at("2026-12-22T22:30:00"), now))
        assertEquals(listOf(120), defaultRemind(true, at("2026-12-21T22:30:00"), now))
        assertEquals(emptyList<Int>(), defaultRemind(false, at("2026-12-21T12:30:00"), now))
    }

    private fun view(now: String, vararg items: AgendaItem) = agendaView(items.toList(), at(now), NEW_YORK)
    private fun List<AgendaItem>.ids() = map(AgendaItem::id)

    @Test fun lateAndTodayAreToDoAndTheClosestRealDeadlineIsFirst() {
        val view = view("2026-12-21T23:50:00", item("late", at("2026-12-15T22:30:00")), item("tonight", at("2026-12-21T22:30:00")),
            item("real", at("2026-12-21T23:55:00")).copy(hard = LocalDate.of(2026, 12, 24)), item("next", at("2026-12-22T00:00:00")),
            item("ticked", at("2026-10-30T22:30:00")).copy(done = true), item("dropped", at("2026-12-21T22:30:00")).copy(dropped = true))
        assertEquals(listOf("real", "late", "tonight"), view.todo.ids())
        assertEquals(listOf(LocalDate.of(2026, 12, 22)), view.ahead.map { it.day })
        assertEquals(listOf("ticked"), view.done.ids())
    }

    @Test fun aWeekLateIsAskedAboutButNeverBeforeItsRealDeadlineIsAWeekGone() {
        val old = item("old", at("2026-12-01T22:30:00"))
        val view = view("2026-12-21T12:00:00", old, old.copy(id = "live", hard = LocalDate.of(2026, 12, 22)), old.copy(id = "missed", hard = LocalDate.of(2026, 12, 15)),
            old.copy(id = "gone", hard = LocalDate.of(2026, 12, 14)), old.copy(id = "repeats", recurring = true), item("late", at("2026-12-15T22:30:00")))
        assertEquals(setOf("old", "gone"), view.ask.ids().toSet())
        assertEquals("live", view.todo.first().id); assertEquals(setOf("live", "missed", "repeats", "late"), view.todo.ids().toSet())
    }

    private fun event(id: String, start: String, end: String, allDay: Boolean = false, repeats: Boolean = false) =
        item(id, at(start), todo = false).copy(end = at(end), allDay = allDay, day = LocalDate.parse(start.take(10)), recurring = repeats)

    @Test fun anEventStandsOnEveryDayItReachesAndMidnightIsNotOne() {
        val night = event("night", "2026-12-20T22:00:00", "2026-12-21T02:00:00")
        val evening = event("evening", "2026-12-20T20:00:00", "2026-12-21T00:00:00")
        val trip = event("trip", "2026-12-19T00:00:00", "2026-12-22T00:00:00", allDay = true)
        assertEquals(listOf("trip", "night"), view("2026-12-21T12:00:00", night, evening, trip).today.ids())
        assertEquals(emptyList<String>(), view("2026-12-22T00:00:00", night, evening, trip).today.ids())
    }

    @Test fun repeatingItemsStandUnderTheirDaysButNotUnderLater() {
        fun rows(now: String) = agendaRows(view(now, event("class", "2027-01-19T08:00:00", "2027-01-19T09:40:00", repeats = true),
            event("lunch", "2027-01-19T12:00:00", "2027-01-19T13:00:00")), at(now), NEW_YORK).filterIsInstance<EventRow>().map { it.id }
        assertEquals(listOf("lunch"), rows("2027-01-04T12:00:00"))
        assertEquals(listOf("class", "lunch"), rows("2027-01-05T12:00:00"))
    }
}
