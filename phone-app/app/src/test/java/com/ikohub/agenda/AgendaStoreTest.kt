package com.ikohub.agenda

import java.io.File
import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class AgendaStoreTest {
    @get:Rule val folder = TemporaryFolder()
    private val now = at("2026-12-22T12:00:00")
    private fun list(syncedAt: Long, vararg items: AgendaItem) = AgendaList(syncedAt, false, items.toList())
    private val synced = AgendaState().received(list(now, item("a", now + HOUR, 0)), emptySet(), now)
    private val done = AgendaEdit("a", AgendaChange.Done, 1, now + 1)
    private fun AgendaState.isDone() = items.single { it.id == "a" }.done

    @Test fun aListKeepsItsGoodItemsAndIgnoresUnknownFields() {
        val list = parseAgendaList("""{"syncedAt":5,"stale":true,"new":{},"items":[
            {"id":"a","uid":"u","kind":"todo","title":"Pay rent","notes":null,"location":null,"start":1000,"end":2000,"allDay":false,
             "day":"2026-12-22","hard":"2027-01-17","done":false,"dropped":false,"remind":[1440,0],"source":null,"link":null,
             "recurring":false,"later":[1]},
            {"title":"no id"}, {"id":"b","start":"soon"}, 7, null,
            {"id":"c","start":3000,"day":"not a day","remind":"x"}]}""")
        assertEquals(listOf("a", "c"), list.items.map { it.id })
        val rent = list.items.first()
        assertEquals("u", rent.uid); assertTrue(rent.todo); assertNull(rent.notes); assertEquals(listOf(1440, 0), rent.remind)
        assertEquals("2027-01-17", rent.hard.toString()); assertTrue(list.stale); assertEquals(5L, list.syncedAt)
    }

    @Test fun anAnswerThatIsNoListNeverReplacesTheSavedCopy() {
        assertThrows(IOException::class.java) { parseAgendaList("""{"error":"x"}""") }
        assertThrows(IOException::class.java) { parseAgendaList("""{"items":[{"title":"all of them broken"}]}""") }
        assertTrue(parseAgendaList("""{"items":[]}""").items.isEmpty())
    }

    @Test fun theFirstSyncRemembersThePastSilently() {
        val first = AgendaState().received(list(now, item("a", now, 0, 30), item("b", now + HOUR, 0)), emptySet(), now)
        val plan = AgendaAlarms.plan(first.items, first.fired, first.snoozes, now)
        assertTrue(plan.post.isEmpty()); assertEquals(now + HOUR, plan.wakeAt)
        // From then on a reminder that is already due does fire.
        val next = first.received(list(now + 1, item("c", now, 0)), emptySet(), now + 1)
        assertEquals(listOf("c"), AgendaAlarms.plan(next.items, next.fired, next.snoozes, now + 1).post.map { it.id })
    }

    @Test fun anOfflineDoneShowsAtOnceAndOutlivesOlderLists() {
        val tapped = synced.edited(done)
        assertTrue(tapped.isDone()); assertEquals(listOf(done), tapped.unsent)
        // Not sent yet: any list predates it.
        assertTrue(tapped.received(list(now + HOUR, item("a", now + HOUR, 0)), emptySet(), now + HOUR).isDone())
        // Sent, then a list read from the calendar before that.
        val sent = tapped.sent(done, now + 10 * MIN)
        val older = sent.received(list(now + 9 * MIN, item("a", now + HOUR, 0)), emptySet(), now + 11 * MIN)
        assertTrue(older.isDone()); assertTrue(older.unsent.isEmpty())
        // Undone somewhere else afterwards: the server wins again.
        val newer = older.received(list(now + 12 * MIN, item("a", now + HOUR, 0)), emptySet(), now + 13 * MIN)
        assertFalse(newer.isDone()); assertTrue(newer.edits.isEmpty())
    }

    @Test fun aSentEditIsForgottenOnceAListShowsIt() {
        val sent = synced.edited(done).sent(done, now + MIN)
        val list = list(now, item("a", now + HOUR, 0).copy(done = true))
        assertTrue(sent.received(list, emptySet(), now + MIN).edits.isEmpty())
    }

    @Test fun aRefusedEditGivesWayToTheServer() {
        val after = synced.edited(done).received(list(now + 2, item("a", now + HOUR, 0)), setOf(done), now + 2)
        assertFalse(after.isDone()); assertTrue(after.edits.isEmpty())
    }

    @Test fun aSecondTapWhileTheFirstIsOnItsWayIsStillSent() {
        val undo = done.copy(value = 0, at = now + 2)
        val state = synced.edited(done).edited(undo).sent(done, now + 3)
        assertFalse(state.isDone()); assertEquals(listOf(undo), state.unsent)
    }

    @Test fun anOfflineMoveChangesTheAlarmAndKeepsTheLength() {
        val event = item("a", now + HOUR, 10, todo = false).copy(end = now + 2 * HOUR)
        val state = AgendaState().received(list(now, event), emptySet(), now)
            .edited(AgendaEdit("a", AgendaChange.Move, now + 5 * HOUR, now + 1))
        assertEquals(now + 6 * HOUR, state.items.single().end)
        assertEquals(now + 5 * HOUR - 10 * MIN, AgendaAlarms.plan(state.items, state.fired, state.snoozes, now).wakeAt)
    }

    @Test fun everythingSurvivesARestart() {
        val file = File(folder.root, "agenda.json")
        val full = item("b", now, 5, 0, todo = false).copy(notes = "n", hard = null, location = "Room 4", link = "https://x.y", recurring = true)
        val state = synced.received(list(now + 1, item("a", now + HOUR, 0), full), emptySet(), now + 1).edited(done)
            .copy(fired = setOf(AgendaMoment("b", now)), snoozes = mapOf("b" to AgendaSnooze(now + HOUR, now)))
        AgendaStore(file).apply { read(); write(state) }
        assertEquals(state, AgendaStore(file).read())
        assertTrue("no half-written file is left", folder.root.list()!!.none { it.endsWith(".part") })
    }

    /** The words are fixed: a release build renames the enum's own names. */
    @Test fun aSavedEditReadsTheSameInEveryVersionAndAnUnknownOneIsLeftOut() {
        val edits = listOf(done, AgendaEdit("b", AgendaChange.Drop, 1, now + 2, now + 3), AgendaEdit("c", AgendaChange.Move, now + HOUR, now + 4))
        val state = synced.copy(edits = edits)
        val json = state.json()
        val rows = json.getJSONArray("edits")
        assertEquals(listOf("done", "drop", "move"), rows.objects().map { it.getString("change") })
        assertEquals(state, AgendaState.parse(json.toString()))
        rows.getJSONObject(1).put("change", "later")
        assertEquals(state.copy(edits = edits - edits[1]), AgendaState.parse(json.toString()))
    }

    @Test fun anUnreadableFileGivesWayToTheBackupWithTheLastTapInIt() {
        val file = File(folder.root, "agenda.json")
        val state = synced.edited(done).copy(fired = setOf(AgendaMoment("b", now)))
        AgendaStore(file).apply { read(); write(synced); write(state) }
        for (broken in listOf("", """{"items":[{"id":""", "\u0000\u0000")) {
            file.writeText(broken)
            val store = AgendaStore(file)
            assertEquals(state, store.read()); assertEquals(listOf(done), store.read().unsent)
            // The next save, even of the same state, repairs the file.
            store.write(state)
            assertEquals(state, AgendaState.parse(file.readText()))
        }
        file.delete()
        assertEquals("a file that is gone", state, AgendaStore(file).read())
    }

    @Test fun anOldServerSendsNoOffersAndABrokenOneCostsNoItem() {
        val item = """{"id":"a","start":5}"""
        assertTrue(parseAgendaList("""{"items":[$item]}""").offers.isEmpty())
        for (odd in listOf("null", "{}", "\"x\"", "[7,null,{\"id\":1},{\"id\":\"x\",\"title\":\"t\",\"start\":1}]"))
            parseAgendaList("""{"items":[$item],"suggestions":$odd}""").let { assertEquals(1, it.items.size); assertTrue(it.offers.isEmpty()) }
        val offers = parseAgendaList("""{"items":[$item],"suggestions":[{"id":7,"title":"Set up\nautopay","why":"","start":5,"hard":"2027-01-22","mailId":15300,"from":""}]}""").offers
        assertEquals(listOf(AgendaOffer(7, "Set up autopay", null, 5, java.time.LocalDate.of(2027, 1, 22), 15300)), offers)
        val state = AgendaState(offers = offers, declined = listOf(AgendaDecline(1, 2), AgendaDecline(3, 4, 5)))
        assertEquals(state, AgendaState.parse(state.json().toString()))
    }

    @Test fun anItemFromTheMailHasNoLinkOfItsNotes() {
        val item = item("a", now).copy(notes = "Pay at https://example.com/x")
        assertEquals("https://example.com/x", linkOf(item))
        assertNull(linkOf(item.copy(source = "mail:15300")))
    }

    @Test fun withNoUsableBackupTheNextListIsNotAFirstSync() {
        val file = File(folder.root, "agenda.json")
        assertEquals("a new phone", AgendaState(), AgendaStore(file).read())
        file.writeText("""{"items":[{"id":""")
        val lost = AgendaStore(file).apply { write(read()) }.read()
        assertEquals("and a restart before the next list changes nothing", lost, AgendaStore(file).read())
        val list = list(now, item("due", now - HOUR, 0), item("old", now - 13 * HOUR, 0), item("next", now + HOUR, 0))
        val next = AgendaStore(file).read().received(list, emptySet(), now)
        val plan = AgendaAlarms.plan(next.items, next.fired, next.snoozes, now)
        assertEquals(listOf("due"), plan.post.map { it.id }); assertEquals(now + HOUR, plan.wakeAt)
    }
}
