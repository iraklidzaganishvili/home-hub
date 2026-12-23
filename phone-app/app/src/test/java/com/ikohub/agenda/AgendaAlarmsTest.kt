package com.ikohub.agenda

import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

internal const val MIN = 60_000L
internal const val HOUR = 60 * MIN
internal val NEW_YORK: ZoneId = ZoneId.of("America/New_York")
internal fun at(local: String) = LocalDateTime.parse(local).atZone(NEW_YORK).toInstant().toEpochMilli()
internal fun item(id: String, start: Long, vararg remind: Int, todo: Boolean = true) = AgendaItem(id, id, todo, "Item $id", null, null,
    start, start, false, LocalDate.of(2026, 12, 22), null, false, false, remind.toList(), null, null, false)

class AgendaAlarmsTest {
    private val now = at("2026-12-22T12:00:00")
    private fun plan(vararg items: AgendaItem, fired: Set<AgendaMoment> = emptySet(),
        snoozes: Map<String, AgendaSnooze> = emptyMap(), now: Long = this.now) = AgendaAlarms.plan(items.toList(), fired, snoozes, now)
    private fun AgendaAlarms.Plan.ids() = post.map { it.id }

    @Test fun eachReminderFiresOnceAndTheNextOneIsArmed() {
        val dentist = item("a", now + HOUR, 60, 10)
        val first = plan(dentist)
        assertEquals(listOf("a"), first.ids()); assertEquals(now + 50 * MIN, first.wakeAt)
        assertTrue(plan(dentist, fired = first.fired, now = now + MIN).post.isEmpty())
        val second = plan(dentist, fired = first.fired, now = now + 50 * MIN)
        assertEquals(listOf("a"), second.ids()); assertNull(second.wakeAt)
    }

    @Test fun nothingFiresEarly() {
        val plan = plan(item("a", now + 1, 0))
        assertTrue(plan.post.isEmpty()); assertTrue(plan.fired.isEmpty()); assertEquals(now + 1, plan.wakeAt)
    }

    @Test fun aReminderMissedWhileThePhoneWasOffFiresOnlyUnderTwelveHours() {
        assertEquals(listOf("late"), plan(item("late", now - 12 * HOUR + 1, 0), item("old", now - 12 * HOUR, 0)).ids())
    }

    @Test fun twoMissedRemindersOfOneItemPostOnce() {
        val plan = plan(item("a", now, 60, 30, 0))
        assertEquals(listOf("a"), plan.ids()); assertEquals(3, plan.fired.size)
    }

    @Test fun doneAndDroppedItemsStaySilent() {
        val plan = plan(item("a", now, 0).copy(done = true), item("b", now + HOUR, 0).copy(dropped = true))
        assertTrue(plan.post.isEmpty()); assertNull(plan.wakeAt)
    }

    @Test fun itemsMinutesApartAllPostWhenTheAlarmComesLate() {
        val items = arrayOf(item("a", now, 0), item("b", now + 3 * MIN, 0), item("c", now + 20 * MIN, 0))
        assertEquals(now + 3 * MIN, plan(*items).wakeAt)
        val late = plan(*items, now = now + 9 * MIN)
        assertEquals(listOf("a", "b"), late.ids()); assertEquals(now + 20 * MIN, late.wakeAt)
    }

    @Test fun aSnoozeRingsAgainOnceUnlessTheItemIsClosedOrMoved() {
        val call = item("a", now - MIN, 0)
        val fired = setOf(AgendaMoment("a", now - MIN))
        val snoozes = mapOf("a" to AgendaSnooze(now + HOUR, call.start))
        assertEquals(now + HOUR, plan(call, fired = fired, snoozes = snoozes).wakeAt)
        val rung = plan(call, fired = fired, snoozes = snoozes, now = now + HOUR)
        assertEquals(listOf("a"), rung.ids()); assertTrue(rung.snoozes.isEmpty())
        assertTrue(plan(call.copy(done = true), fired = fired, snoozes = snoozes, now = now + HOUR).post.isEmpty())
        assertTrue(plan(call.copy(start = now + 48 * HOUR), fired = fired, snoozes = snoozes, now = now + HOUR).post.isEmpty())
    }

    @Test fun aMovedItemFiresAtItsNewTimeAndNotTwiceWhenMovedBack() {
        val fired = plan(item("a", now, 0)).fired
        val moved = plan(item("a", now + 24 * HOUR, 0), fired = fired)
        assertTrue(moved.post.isEmpty()); assertEquals(now + 24 * HOUR, moved.wakeAt)
        assertTrue(plan(item("a", now, 0), fired = moved.fired, now = now + MIN).post.isEmpty())
    }

    @Test fun aClockSetBackDoesNotRepeatAReminder() {
        val fired = plan(item("a", now, 0)).fired
        val back = plan(item("a", now, 0), fired = fired, now = now - 2 * HOUR)
        assertNull(back.wakeAt)
        assertTrue(plan(item("a", now, 0), fired = back.fired, now = now).post.isEmpty())
    }

    @Test fun aDaylightSavingNightKeepsMinutesBeforeStartExact() {
        // 2027-03-14: 2 AM does not exist, so 9 AM is 8 real hours after midnight.
        val start = at("2027-03-14T09:00:00")
        val plan = plan(item("a", start, 540, 60), now = at("2027-03-13T12:00:00"))
        assertEquals(at("2027-03-13T23:00:00"), plan.wakeAt)
        val night = plan(item("a", start, 540, 60), now = at("2027-03-13T23:00:00"))
        assertEquals(listOf("a"), night.ids()); assertEquals(at("2027-03-14T08:00:00"), night.wakeAt)
    }

    @Test fun theDayInWordsFollowsTheLocalCalendar() {
        val late = item("a", at("2026-12-22T22:30:00"), 0)
        fun words(now: String) = AgendaNotify.text(late, at(now), NEW_YORK)
        assertEquals(4, listOf("2026-12-21T23:59:00", "2026-12-22T00:01:00", "2026-12-22T23:00:00", "2026-12-23T00:01:00").map(::words).toSet().size)
        // All day: the server's date counts, wherever the phone is.
        val day = late.copy(allDay = true, start = at("2026-12-22T00:00:00"))
        assertEquals(AgendaNotify.text(day, now, NEW_YORK), AgendaNotify.text(day, now, ZoneId.of("America/Los_Angeles")))
    }

    @Test fun shownRemindersOfClosedGoneOrMovedItemsAreTakenBack() {
        val kept = item("kept", now, 0)
        val shown = listOf("kept", "done", "gone", "moved").associateWith { AgendaNotify.Shown(now, "") }
        val items = listOf(kept, item("done", now, 0).copy(done = true), item("moved", now + HOUR, 0))
        assertEquals(setOf("done", "gone", "moved"), AgendaNotify.outdated(shown, items))
        assertFalse(AgendaNotify.isAgenda("mail:1")); assertFalse(AgendaNotify.isAgenda(null))
        assertFalse("opening the app takes the summary away", AgendaNotify.isAgenda(AgendaNotify.MORNING))
    }

    // ---------------------------------------------------------------- pings: the deadline's last 3 mornings, the evening of the day

    private val times = AgendaTimes()
    private fun pinged(vararg items: AgendaItem, now: String, fired: Set<AgendaMoment> = emptySet(), snoozes: Map<String, AgendaSnooze> = emptyMap(),
        times: AgendaTimes = this.times) = AgendaAlarms.plan(items.toList(), fired, snoozes, at(now), times, NEW_YORK)
    /** Every moment it rings at, from [from] on, as the alarms would find them. */
    private fun rings(item: AgendaItem, from: String, times: AgendaTimes = this.times): List<String> {
        val found = ArrayList<String>()
        var fired = emptySet<AgendaMoment>()
        var next: Long? = at(from)
        while (next != null) {
            val plan = AgendaAlarms.plan(listOf(item), fired, emptyMap(), next, times, NEW_YORK)
            if (plan.post.isNotEmpty()) found += LocalDateTime.ofInstant(java.time.Instant.ofEpochMilli(next), NEW_YORK).toString()
            fired = plan.fired; next = plan.wakeAt
        }
        return found
    }
    /** Only today's: those of an earlier day never ring anyway. */
    private fun overtaken(before: List<AgendaItem>, items: List<AgendaItem>, now: String, was: AgendaTimes? = this.times, times: AgendaTimes = this.times) =
        AgendaAlarms.overtaken(before, was, items, times, at(now), NEW_YORK).map { it.at }.filterTo(HashSet()) { it >= at(now.take(10) + "T00:00:00") }

    @Test fun aToDoRingsOnTheEveningOfItsDayEvenWhenItsTimeIsPast() {
        val todo = item("a", at("2026-12-22T09:00:00"))
        assertEquals(listOf("2026-12-22T19:00"), rings(todo, "2026-12-21T12:00:00"))
        for (no in listOf(todo.copy(todo = false), todo.copy(done = true), todo.copy(dropped = true), todo.copy(recurring = true)))
            assertTrue(rings(no, "2026-12-21T12:00:00").isEmpty())
        assertTrue(rings(todo, "2026-12-21T12:00:00", times.copy(evenings = false)).isEmpty())
        // All day: the server's date counts.
        assertEquals(listOf("2026-12-24T19:00"), rings(todo.copy(allDay = true, day = LocalDate.of(2026, 12, 24)), "2026-12-21T12:00:00"))
    }

    @Test fun aRealDeadlineRingsOnItsLastThreeMorningsWhateverTheSwitchesSay() {
        val week = item("a", at("2026-12-30T22:30:00")).copy(hard = LocalDate.of(2026, 12, 24), recurring = true)
        val mornings = listOf("2026-12-22T08:30", "2026-12-23T08:30", "2026-12-24T08:30")
        assertEquals("earlier than the day he planned it for", mornings, rings(week, "2026-12-20T12:00:00", times.copy(summary = false, evenings = false)))
        assertTrue(rings(week.copy(done = true), "2026-12-20T12:00:00").isEmpty())
        // Its occurrences share the deadline: one ping, not one for each.
        val series = Array(4) { week.copy(id = "a_$it", start = week.start + it * 24 * HOUR) }
        assertEquals(listOf("a_0"), pinged(*series, now = "2026-12-23T08:30:00").ids())
    }

    @Test fun aPingNextToOneOfItsOwnRemindersIsLeftOut() {
        val start = at("2026-12-22T22:30:00")
        fun evening(vararg remind: Int) = AgendaAlarms.eveningPing(item("a", start, *remind), times, NEW_YORK) != null
        assertFalse("20:30", evening(1440, 120)); assertFalse("22:00", evening(30)); assertFalse("16:00", evening(390))
        assertTrue("22:01", evening(29)); assertTrue("15:59", evening(391)); assertTrue("the evening before", evening(1440 + 210))
        // Only the morning that has one beside it.
        val dentist = item("a", at("2026-12-23T10:00:00"), 60).copy(hard = LocalDate.of(2026, 12, 23))
        assertEquals(listOf("2026-12-21T08:30", "2026-12-22T08:30", "2026-12-23T09:00", "2026-12-23T19:00"), rings(dentist, "2026-12-20T12:00:00"))
    }

    @Test fun aPingUnderAnInOneHourStillRunningIsSwallowedAndNothingElseIs() {
        val todo = item("a", at("2026-12-22T12:00:00"))
        val snoozes = mapOf("a" to AgendaSnooze(at("2026-12-22T19:20:00"), todo.start))
        val evening = pinged(todo, now = "2026-12-22T19:00:00", snoozes = snoozes)
        assertTrue(evening.post.isEmpty()); assertEquals(at("2026-12-22T19:20:00"), evening.wakeAt)
        val hour = pinged(todo, now = "2026-12-22T19:20:00", snoozes = evening.snoozes, fired = evening.fired)
        assertEquals(listOf("a"), hour.ids()); assertNull(hour.wakeAt)
        assertTrue("remembered", pinged(todo, now = "2026-12-22T19:30:00", fired = hour.fired).post.isEmpty())
        // Its own reminder rings all the same.
        assertEquals(listOf("a"), pinged(todo.copy(remind = listOf(0)), now = "2026-12-22T12:00:00", snoozes = snoozes).ids())
    }

    @Test fun aMissedPingRingsLaterThatDayAndNeverOnAnother() {
        val todo = item("a", at("2026-12-30T22:30:00")).copy(hard = LocalDate.of(2026, 12, 22))
        assertEquals("over 12 hours", listOf("a"), pinged(todo, now = "2026-12-22T23:59:00").ids())
        assertTrue(pinged(todo, now = "2026-12-23T00:00:00").post.isEmpty())
    }

    @Test fun aPingAlreadyPastWhenThePhoneFirstHearsOfItIsNotRung() {
        val evening = at("2026-12-22T19:00:00"); val morning = at("2026-12-22T08:30:00")
        val todo = item("a", at("2026-12-22T12:00:00"))
        val due = todo.copy(hard = LocalDate.of(2026, 12, 22))
        val now = "2026-12-22T20:00:00"
        assertEquals("known all along, so missed", emptySet<Long>(), overtaken(listOf(due), listOf(due), now))
        assertEquals("new", setOf(evening, morning), overtaken(emptyList(), listOf(due), now))
        assertEquals("another day", setOf(evening), overtaken(listOf(todo.copy(start = todo.start + 48 * HOUR)), listOf(todo), now))
        assertEquals("another deadline", setOf(morning), overtaken(listOf(todo), listOf(due), now))
        assertEquals("a tick taken back", setOf(evening), overtaken(listOf(todo.copy(done = true)), listOf(todo), now))
        assertEquals("the first run of this version", setOf(evening, morning), overtaken(listOf(due), listOf(due), now, was = null))
        val later = times.copy(evening = LocalTime.of(21, 0))
        assertEquals("a time moved back", setOf(evening), overtaken(listOf(todo), listOf(todo), now, was = later))
        assertEquals("a switch put on", setOf(evening), overtaken(listOf(todo), listOf(todo), now, was = times.copy(evenings = false)))
        assertEquals("a time moved ahead", emptySet<Long>(), overtaken(listOf(todo), listOf(todo), now, times = later))
        assertEquals(at("2026-12-22T21:00:00"), pinged(todo, now = now, times = later, fired = setOf(AgendaMoment("a", evening))).wakeAt)
    }

    @Test fun aPingThatRangDoesNotRingAgainInAnotherTimeZone() {
        val los = ZoneId.of("America/Los_Angeles")
        val times = times.copy(evenings = false)
        val todo = item("a", at("2026-12-30T22:30:00")).copy(hard = LocalDate.of(2026, 12, 22))
        fun step(state: AgendaState, now: Long, zone: ZoneId) = state.knowing(state, times, now, zone).let { known ->
            AgendaAlarms.plan(known.items, known.fired, emptyMap(), now, times, zone).let { it to known.copy(fired = it.fired) } }
        fun home(vararg clocks: String) = clocks.fold(AgendaState(listOf(todo), times = times, zone = NEW_YORK.id)) { state, clock -> step(state, at(clock), NEW_YORK).second }
        // Lands at 10:00 and at 7:00 there.
        for (landing in listOf("2026-12-22T13:00:00", "2026-12-22T10:00:00")) {
            val (plan, _) = step(home("2026-12-22T08:30:00"), at(landing), los)
            assertTrue(landing, plan.post.isEmpty()); assertNull(landing, plan.wakeAt)
        }
        // Not rung before he left: it still comes, at 8:30 there.
        assertEquals(at("2026-12-22T11:30:00"), step(home("2026-12-22T08:00:00"), at("2026-12-22T08:10:00"), los).first.wakeAt)
        // Rung there at 8:30, back in New York that evening.
        val west = step(AgendaState(listOf(todo), times = times, zone = los.id), at("2026-12-22T11:30:00"), los)
        assertEquals(listOf("a"), west.first.ids()); assertTrue(step(west.second, at("2026-12-22T19:30:00"), NEW_YORK).first.post.isEmpty())
    }

    @Test fun pingsKeepTheClockOnADaylightSavingDay() {
        val todo = item("a", at("2027-03-14T12:00:00")).copy(hard = LocalDate.of(2027, 3, 14))
        assertEquals(listOf("2027-03-12T08:30", "2027-03-13T08:30", "2027-03-14T08:30", "2027-03-14T19:00"), rings(todo, "2027-03-11T12:00:00"))
        // 2:30 does not exist that night.
        assertEquals(listOf("2027-03-13T02:30", "2027-03-14T03:30", "2027-03-14T19:00"), rings(todo, "2027-03-13T00:00:00", times.copy(morning = LocalTime.of(2, 30))))
    }

    @Test fun anItemWithADateFromNowhereCostsTheOthersNothing() {
        val odd = item("odd", now + HOUR, 0).copy(hard = LocalDate.MAX)
        val plan = pinged(odd, item("a", now, 0), now = "2026-12-22T12:00:00")
        assertEquals(listOf("a"), plan.ids()); assertEquals(now + HOUR, plan.wakeAt)
    }

    // ---------------------------------------------------------------- the morning summary

    @Test fun theSummaryComesOnceADayAndNotAfterTheMorning() {
        fun due(now: String, said: Long = 0, times: AgendaTimes = this.times) = AgendaMorning.due(at(now), said, times, NEW_YORK)
        fun next(now: String, said: Long = 0) = AgendaMorning.next(at(now), said, times, NEW_YORK)
        val today = at("2026-12-22T08:30:00")
        assertNull(due("2026-12-22T08:29:59")); assertEquals(today, next("2026-12-22T08:29:59"))
        assertEquals(today, due("2026-12-22T08:30:00")); assertEquals(today, due("2026-12-22T12:29:00")); assertNull(due("2026-12-22T12:30:00"))
        assertNull(due("2026-12-22T08:31:00", said = today)); assertNull(due("2026-12-22T09:00:00", times = times.copy(summary = false)))
        assertEquals(at("2026-12-23T08:30:00"), next("2026-12-22T08:30:00"))
        assertEquals("the clock was set back", at("2026-12-23T08:30:00"), next("2026-12-22T07:00:00", said = today))
        assertEquals(at("2027-03-14T08:30:00"), next("2027-03-13T09:00:00"))
    }

    @Test fun aNewTimeForTheSummaryCountsFromNowOn() {
        val today = at("2026-12-22T08:30:00")
        fun said(was: AgendaTimes?, now: String, said: Long = 0, times: AgendaTimes = this.times) = AgendaMorning.said(said, was, times, at(now), NEW_YORK)
        assertEquals("the first run", today, said(null, "2026-12-22T09:00:00")); assertEquals(0, said(null, "2026-12-22T08:00:00"))
        assertEquals("moved to a time that is past", today, said(times.copy(morning = LocalTime.of(10, 0)), "2026-12-22T09:00:00"))
        assertEquals("moved ahead, so it comes at the new time", 0, said(times, "2026-12-22T09:00:00", today, times.copy(morning = LocalTime.of(10, 0))))
        assertEquals("only the evening changed", 7, said(times.copy(evening = LocalTime.of(20, 0)), "2026-12-22T09:00:00", said = 7))
    }

    private fun words(now: String, vararg items: AgendaItem, offers: Int = 0) =
        morningWords(AgendaState(items.toList(), offers = List(offers) { AgendaOffer(it.toLong(), "Offer", null, 0, null, null) }), at(now), NEW_YORK)

    @Test fun theSummarySaysWhatMattersMostFirstAndNothingOnAnEmptyDay() {
        val now = "2026-12-22T08:30:00"
        val today = LocalDate.of(2026, 12, 22)
        val tomorrow = item("tomorrow", at("2026-12-23T22:30:00"))
        assertNull(words(now)); assertNull(words(now, tomorrow, item("over", at("2026-12-22T07:00:00"), todo = false),
            item("break", at("2026-12-19T00:00:00"), todo = false).copy(end = at("2027-01-04T00:00:00"), allDay = true, day = LocalDate.of(2026, 12, 19)),
            item("ticked", at("2026-12-22T22:30:00")).copy(done = true)))
        val day = arrayOf(item("event", at("2026-12-22T09:50:00"), todo = false), item("late", at("2026-12-18T22:30:00")), item("today", at("2026-12-22T22:30:00")),
            tomorrow.copy(id = "soon", title = "Item soon", hard = today.plusDays(2)), item("missed", at("2026-12-20T22:30:00")).copy(hard = today.minusDays(1)),
            item("deadline", at("2026-12-25T22:30:00")).copy(hard = today))
        val said = checkNotNull(words(now, *day))
        assertEquals(listOf("deadline", "missed", "soon", "today", "late", "event"), said.lines.map { it.substringAfterLast(' ') })
        assertEquals(1, checkNotNull(words(now, offers = 2)).lines.size)
        val full = checkNotNull(words(now, *day, *Array(3) { item("more$it", at("2026-12-22T2$it:00:00"), todo = false) }, item("old", at("2026-12-01T22:30:00")), offers = 1))
        assertEquals("6, how many more, the mail, the old one", 9, full.lines.size); assertTrue("+3" in full.lines[6])
    }

    @Test fun theDetailClaimsOnlyThePingsStillToCome() {
        val todo = item("a", at("2026-12-24T12:00:00")).copy(hard = LocalDate.of(2026, 12, 24))
        fun lines(now: String, item: AgendaItem = todo) = pingLines(item, times, at(now), NEW_YORK).size
        assertEquals(2, lines("2026-12-20T12:00:00")); assertEquals(1, lines("2026-12-24T12:00:00")); assertEquals(0, lines("2026-12-24T19:00:00"))
        assertEquals("its own at 20:30", 1, lines("2026-12-20T12:00:00", todo.copy(start = at("2026-12-24T22:30:00"), remind = listOf(120))))
        assertEquals(0, lines("2026-12-20T12:00:00", todo.copy(done = true)))
    }
}
