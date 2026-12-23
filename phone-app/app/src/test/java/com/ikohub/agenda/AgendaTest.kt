package com.ikohub.agenda

import android.app.AlarmManager
import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.os.Looper
import android.provider.Settings
import android.service.notification.StatusBarNotification
import com.ikohub.HttpStatusException
import com.ikohub.HubConfig
import com.ikohub.MainActivity
import com.ikohub.notify.HubAlerts
import com.ikohub.notify.NotifyCategory
import com.ikohub.notify.NotifyPrefs
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowNotificationManager

/** The phone's notification service, which can refuse a post, see the app die around it, or report it only later ([late]). */
@Implements(NotificationManager::class)
class ShakyNotifications : ShadowNotificationManager() {
    companion object {
        var before: (String) -> Unit = {}
        var after: (String) -> Unit = {}
        var late = false
    }
    @Implementation public override fun getActiveNotifications(): Array<StatusBarNotification> =
        if (late) emptyArray() else super.getActiveNotifications()
    @Implementation override fun notify(tag: String?, id: Int, notification: Notification?) {
        before(tag.orEmpty()); super.notify(tag, id, notification); after(tag.orEmpty())
    }
}

/** Not an Exception, so no code of the app catches it and goes on: nothing after it runs, as when the process dies. */
private class Died : Error()

/** The whole path on a fake phone: a list comes in, the alarm is set, the reminder shows, its buttons work. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, shadows = [ShakyNotifications::class])
class AgendaTest {
    private val context: Application = RuntimeEnvironment.getApplication()
    private val manager = context.getSystemService(NotificationManager::class.java)
    private val now = System.currentTimeMillis()
    private fun armed() = shadowOf(context.getSystemService(AlarmManager::class.java)).peekNextScheduledAlarm()
    private fun shown() = manager.activeNotifications.filter { it.tag != AgendaNotify.GROUP }.associate { it.tag to it.notification }
    private fun grouped() = manager.activeNotifications.any { it.tag == AgendaNotify.GROUP }
    private fun receive(vararg items: AgendaItem, at: Long = now) = runBlocking {
        Agenda.settle(context, at) { it.received(AgendaList(at, false, items.toList()), emptySet(), at) }
    }
    private fun Notification.intent(title: String): Intent = shadowOf(actions.single { it.title == title }.actionIntent).savedIntent

    /** A new process: only what is on disk is known. */
    private fun restart() {
        ShakyNotifications.before = {}; ShakyNotifications.after = {}; ShakyNotifications.late = false
        Agenda::class.java.getDeclaredField("held").apply { isAccessible = true }.set(null, null)
    }
    /** The next alarm goes off, which takes it off Android's list. Returns its time. */
    private fun ring(): Long {
        val alarm = checkNotNull(armed()) { "no alarm is left" }
        context.getSystemService(AlarmManager::class.java).cancel(checkNotNull(alarm.operation))
        return alarm.triggerAtMs
    }
    private fun Notification.silent() = groupAlertBehavior == Notification.GROUP_ALERT_SUMMARY

    @Before fun cleanPhone() {
        restart()
        shadowOf(context).grantPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
        // What rings by the clock on the wall has its own tests, at times of their own.
        AgendaTimes.save(context, AgendaTimes(summary = false, evenings = false))
        runBlocking { Agenda.settle(context, now) { AgendaState() } }
        receive()
    }

    @Test fun aDueItemPostsAndTheNextMomentIsArmed() {
        receive(item("a", now, 0), item("b/ü 1", now + HOUR, 0), item("c", now, 0, todo = false))
        assertEquals(setOf("agenda:a", "agenda:c"), shown().keys)
        val alarm = checkNotNull(armed())
        assertEquals(now + HOUR, alarm.triggerAtMs); assertEquals(AlarmManager.RTC_WAKEUP, alarm.type); assertTrue(alarm.isAllowWhileIdle)
        val todo = shown().getValue("agenda:a")
        assertEquals(3, todo.actions.size)
        assertEquals("only a to-do can be done", 2, shown().getValue("agenda:c").actions.size)
        val tap = shadowOf(todo.contentIntent).savedIntent
        assertEquals(MainActivity::class.java.name, tap.component?.className)
        assertEquals("com.ikohub.OPEN_AGENDA", tap.action); assertEquals("a", tap.getStringExtra("agenda_id"))
        assertEquals("a", todo.intent("Done").getStringExtra("agenda_id"))
        assertEquals("c", shown().getValue("agenda:c").intent("In 1 hour").getStringExtra("agenda_id"))
    }

    @Test fun doneClosesTheReminderAndWaitsToBeSent() = runBlocking {
        receive(item("a", now, 0), item("b", now + HOUR, 0))
        Agenda.done(context, "a"); Agenda.done(context, "b")
        assertTrue(shown().isEmpty()); assertNull(armed())
        assertEquals(listOf("a", "b"), Agenda.store(context).read().unsent.map { it.uid })
    }

    @Test fun inOneHourClosesTheReminderAndSetsTheAlarm() = runBlocking {
        receive(item("a", now, 0))
        Agenda.snooze(context, "a")
        assertTrue(shown().isEmpty())
        val at = checkNotNull(armed()).triggerAtMs
        assertTrue(at - now in HOUR..HOUR + MIN)
        Agenda.settle(context, at)
        assertEquals(setOf("agenda:a"), shown().keys)
    }

    private fun waitFor(what: () -> Boolean) {
        val until = System.currentTimeMillis() + 10_000
        while (!what() && System.currentTimeMillis() < until) { shadowOf(Looper.getMainLooper()).idle(); Thread.sleep(20) }
        assertTrue(what())
    }

    /** Through the manifest's receiver, as Android does it. Not Done: its receiver path talks to the real server. */
    @Test fun theAlarmTheButtonAndARestartReachTheReceiver() {
        val soon = System.currentTimeMillis() + 300
        receive(item("a", soon, 0), item("b", now + 5 * HOUR, 0))
        val alarm = checkNotNull(armed())
        assertEquals(soon, alarm.triggerAtMs); assertTrue(shown().isEmpty())
        Thread.sleep(400)
        checkNotNull(alarm.operation).send()
        waitFor { "agenda:a" in shown() && armed()?.triggerAtMs == now + 5 * HOUR }
        shown().getValue("agenda:a").actions.single { it.title == "In 1 hour" }.actionIntent.send()
        waitFor { shown().isEmpty() && checkNotNull(armed()).triggerAtMs < now + 2 * HOUR }
        // A restart: Android forgot the alarms.
        while (armed() != null) ring()
        context.sendBroadcast(Intent(Intent.ACTION_BOOT_COMPLETED).setPackage(context.packageName))
        waitFor { (armed()?.triggerAtMs ?: 0) in now + HOUR..now + 2 * HOUR }
    }

    @Test fun switchedOffStaysSilentAndDoesNotCatchUpLater() = runBlocking {
        NotifyPrefs.set(context, NotifyCategory.Agenda, false)
        receive(item("a", now, 0))
        NotifyPrefs.set(context, NotifyCategory.Agenda, true)
        Agenda.settle(context, now + MIN)
        assertTrue(shown().isEmpty())
    }

    /** hub-api with a calendar of its own; [down] = no connection, [refuse] = the status it answers a change with. */
    private inner class FakeServer(var items: List<AgendaItem>) : AgendaServer {
        var down = false
        var refuse: Int? = null
        val got = ArrayList<AgendaEdit>()
        override suspend fun list(): AgendaList {
            if (down) throw IOException("no connection")
            return AgendaList(System.currentTimeMillis(), false, items, offers)
        }
        /** The write lands, the answer does not. */
        var mute = false
        /** As the real one: the id comes from the whole request, so the same request finds the item it made before. */
        override suspend fun add(new: AgendaNew): AgendaItem {
            if (down) throw IOException("no connection")
            val id = "ag${new.body}"
            val made = items.find { it.id == id } ?: AgendaItem(id, id, new.todo, new.title, null, new.location, new.start, new.end ?: new.start, false,
                null, new.hard, false, false, new.remind, new.source, null, false).also { items = items + it }
            if (mute) throw java.net.SocketTimeoutException("timeout")
            return made
        }
        override suspend fun send(edit: AgendaEdit) {
            if (down) throw IOException("no connection")
            refuse?.let { throw HttpStatusException(it, "no") }
            got += edit
            items = items.map(edit::applyTo)
        }
        var offers = emptyList<AgendaOffer>()
        val declined = ArrayList<Long>()
        override suspend fun answer(offer: Long, add: Boolean): AgendaItem? {
            if (down) throw IOException("no connection")
            refuse?.let { throw HttpStatusException(it, "no") }
            val made = if (add) item("mail$offer", offers.find { it.id == offer }?.start ?: now, 1440, 120) else null
            if (made != null) items = items.filterNot { it.id == made.id } + made else declined += offer
            offers = offers.filterNot { it.id == offer }
            if (mute) throw java.net.SocketTimeoutException("timeout")
            return made
        }
    }
    private val config = HubConfig("http://100.64.0.1:1", "http://100.64.0.1:1", "token")
    private suspend fun sync(server: AgendaServer) = runCatching { Agenda.sync(context, config, server) }.isSuccess
    private fun isDone(id: String) = Agenda.store(context).read().items.single { it.id == id }.done

    @Test fun aDoneTappedOfflineIsSentOnTheNextSyncThatGetsThrough() = runBlocking {
        val server = FakeServer(listOf(item("a", now + HOUR, 0), item("b", now + 2 * HOUR, 0)))
        assertTrue(sync(server)); assertEquals(now + HOUR, armed()?.triggerAtMs)
        server.down = true
        Agenda.done(context, "a")
        assertFalse(sync(server))
        assertTrue(isDone("a")); assertEquals(now + 2 * HOUR, armed()?.triggerAtMs)
        server.down = false
        assertTrue(sync(server)); assertTrue(sync(server))
        assertEquals("sent once", listOf("a"), server.got.map { it.uid }); assertTrue(isDone("a"))
    }

    @Test fun aChangeTheCalendarCannotTakeNowIsKeptAndOneItRefusesIsDropped() = runBlocking {
        val server = FakeServer(listOf(item("a", now + HOUR, 0)))
        sync(server); Agenda.done(context, "a")
        server.refuse = 502
        assertFalse(sync(server)); assertTrue(isDone("a"))
        server.refuse = 409
        assertTrue(sync(server)); assertFalse(isDone("a")); assertEquals(now + HOUR, armed()?.triggerAtMs)
        restart()
        assertEquals("said until he has seen it", 1, stored().refused.size)
        assertTrue(sync(server)); assertEquals(1, stored().refused.size)
    }

    /** Without the group, or with it only afterwards, Android 16 silences the second reminder. */
    @Test fun everyReminderJoinsTheGroupThatIsAlreadyThereAndTheLastTakesItAlong() = runBlocking {
        val order = ArrayList<String>()
        ShakyNotifications.before = { order += it }
        receive(item("a", now, 0), item("b", now, 0))
        assertEquals(AgendaNotify.GROUP, order.first())
        assertTrue(shown().values.all { it.group == AgendaNotify.GROUP })
        assertEquals("one sound for what comes at once", listOf(false, true), listOf("agenda:a", "agenda:b").map { shown().getValue(it).silent() })
        HubAlerts.clearOnOpen(context); assertTrue(grouped())
        Agenda.done(context, "a"); assertTrue(grouped()); assertEquals(setOf("agenda:b"), shown().keys)
        Agenda.snooze(context, "b"); assertFalse(grouped())
    }

    @Test fun whatIkoHasNotAnsweredIsBackAfterARestart() = runBlocking {
        receive(item("a", now, 0), item("b", now, 0), item("c", now, 0), item("d", now, 0))
        Agenda.done(context, "b"); Agenda.snooze(context, "c"); Agenda.swiped(context, "d")
        manager.cancelAll(); restart()
        Agenda.settle(context); assertTrue("only when Android emptied the shade", shown().isEmpty())
        Agenda.settle(context, emptied = true)
        assertEquals(setOf("agenda:a"), shown().keys); assertTrue(shown().getValue("agenda:a").silent())
    }

    /** The group takes every reminder along, so it must not go while Android has not yet reported one just posted. */
    @Test fun theGroupStaysForAReminderAndroidDoesNotReportYet() = runBlocking {
        ShakyNotifications.late = true
        receive(item("a", now, 0), item("b", now, 0))
        Agenda.done(context, "a")
        ShakyNotifications.late = false; assertTrue(grouped())
        manager.cancelAll(); ShakyNotifications.late = true
        Agenda.settle(context, emptied = true)
        ShakyNotifications.late = false; assertTrue(grouped()); assertEquals(setOf("agenda:b"), shown().keys)
    }

    @Test fun aDeathDuringTheRestartStillBringsTheReminderBack() = runBlocking {
        receive(item("a", now, 0))
        manager.cancelAll(); restart()
        Settings.Global.putInt(context.contentResolver, Settings.Global.BOOT_COUNT, 7)
        ShakyNotifications.before = { throw Died() }
        assertTrue(runCatching { Agenda.settle(context, emptied = true) }.isFailure)
        restart(); ring()
        Agenda.settle(context)
        assertEquals(setOf("agenda:a"), shown().keys); assertTrue(shown().getValue("agenda:a").silent())
        manager.cancelAll(); Agenda.settle(context); assertTrue("once per restart", shown().isEmpty())
    }

    @Test fun openingTheAppLeavesRemindersInTheShade() = runBlocking {
        receive(item("a", now, 0))
        manager.notify("mail:1", 0, Notification.Builder(context, "agenda").setSmallIcon(android.R.drawable.ic_delete).build())
        HubAlerts.clearOnOpen(context)
        assertEquals(setOf("agenda:a"), shown().keys)
    }

    @Test fun aDeathBeforeAnythingRanCostsAMinuteNotTheReminder() = runBlocking {
        receive(item("a", now + HOUR, 0))
        val due = ring()
        restart()
        val again = ring()
        assertTrue(again - due in 0..2 * MIN)
        Agenda.settle(context, again)
        assertEquals(setOf("agenda:a"), shown().keys); assertNull(armed())
    }

    @Test fun aDeathBeforeThePostCostsAMinuteNotTheReminder() = runBlocking {
        receive(item("a", now + HOUR, 0), item("b", now + 9 * HOUR, 0))
        val due = now + HOUR
        ShakyNotifications.before = { throw Died() }
        assertTrue(runCatching { Agenda.settle(context, due) }.isFailure); assertTrue(shown().isEmpty())
        restart()
        val again = ring()
        assertTrue(again - due in 0..2 * MIN)
        Agenda.settle(context, again)
        assertEquals(setOf("agenda:a"), shown().keys); assertEquals(now + 9 * HOUR, armed()?.triggerAtMs)
    }

    @Test fun aDeathBeforeTheSaveRepeatsTheReminderSilently() = runBlocking {
        receive(item("a", now + HOUR + MIN, 60, 0))
        ShakyNotifications.after = { if (it != AgendaNotify.GROUP) throw Died() }
        assertTrue(runCatching { Agenda.settle(context, now + MIN) }.isFailure)
        assertFalse(shown().getValue("agenda:a").silent())
        restart()
        val again = ring()
        assertTrue(again - now in 0..3 * MIN)
        Agenda.settle(context, again)
        assertTrue(shown().getValue("agenda:a").silent()); assertEquals(now + HOUR + MIN, armed()?.triggerAtMs)
        // The item's next reminder is a new one.
        Agenda.settle(context, now + HOUR + MIN)
        assertFalse(shown().getValue("agenda:a").silent()); assertNull(armed())
    }

    @Test fun aPostThatFailsIsTriedAgainAndTheOthersAreNot() = runBlocking {
        ShakyNotifications.before = { if (it == "agenda:a") error("no") }
        receive(item("a", now, 0), item("b", now, 0))
        assertEquals(setOf("agenda:b"), shown().keys)
        manager.cancel("agenda:b", 0)
        restart()
        val again = ring()
        assertTrue(again - now in 0..2 * MIN)
        Agenda.settle(context, again)
        assertEquals(setOf("agenda:a"), shown().keys); assertNull(armed())
    }

    @Test fun aSaveThatFailsIsTriedAgainWithoutASecondReminder() = runBlocking {
        receive(item("a", now + HOUR, 0))
        val inTheWay = File(context.filesDir, "agenda.json.part").apply { mkdirs() }
        assertTrue(runCatching { Agenda.settle(context, now + HOUR) }.isFailure)
        assertEquals(setOf("agenda:a"), shown().keys)
        inTheWay.delete(); manager.cancel("agenda:a", 0)
        val again = ring()
        assertTrue(again - now - HOUR in 0..2 * MIN)
        Agenda.settle(context, again); restart(); Agenda.settle(context, again)
        assertTrue(shown().isEmpty()); assertNull(armed())
    }

    @Test fun aPostThatFailsAfterInOneHourIsTriedAgain() = runBlocking {
        receive(item("a", now, 0)); Agenda.snooze(context, "a")
        ShakyNotifications.before = { error("no") }
        val due = ring()
        Agenda.settle(context, due); assertTrue(shown().isEmpty())
        restart()
        Agenda.settle(context, ring())
        assertEquals(setOf("agenda:a"), shown().keys); assertNull(armed())
    }

    /** No usable copy at all: what is in the shade stays, and the next list rings what is under 12 hours late. */
    @Test fun aLostCopyTakesNoReminderBackAndRingsLateOnesOnTheNextSync() = runBlocking {
        receive(item("a", now, 0))
        restart()
        checkNotNull(context.filesDir.listFiles()).filter { it.name.startsWith("agenda.json") }.forEach { it.writeText("{") }
        Agenda.settle(context, now + MIN)
        assertEquals(setOf("agenda:a"), shown().keys)
        restart()
        receive(item("a", now, 0), item("late", now - 11 * HOUR, 0), item("old", now - 13 * HOUR, 0), at = now + 2 * MIN)
        assertEquals(setOf("agenda:a", "agenda:late"), shown().keys)
    }

    /** What keeps Done's receiver inside Android's limit: its 8 s cut a server that takes the connection and stays quiet. */
    @Test fun aServerThatNeverAnswersIsLeftOnTime() = runBlocking {
        ServerSocket(0, 5, InetAddress.getByName("127.0.0.1")).use { quiet ->
            val url = "https://127.0.0.1:${quiet.localPort}"
            Agenda.done(context, "a")
            val from = System.nanoTime()
            val result = runCatching { withTimeout(1_000) { Agenda.sync(context, HubConfig(url, url, "token")) } }
            assertTrue("$result", result.exceptionOrNull() is TimeoutCancellationException)
            assertTrue((System.nanoTime() - from) / 1_000_000 in 900..2_500)
        }
    }

    // ---------------------------------------------------------------- pings and the morning summary

    private val zone = ZoneId.systemDefault()
    private val tomorrow = LocalDate.now().plusDays(1)
    private fun on(clock: String, day: LocalDate = tomorrow) = momentOf(day, LocalTime.parse(clock), zone)
    /** Everything on, on a phone that has had this version since midnight of [tomorrow]. */
    private fun allOn(vararg items: AgendaItem) {
        AgendaTimes.save(context, AgendaTimes())
        receive(*items, at = on("00:00"))
        assertTrue(shown().isEmpty())
    }
    private fun settle(clock: String) = runBlocking { Agenda.settle(context, on(clock)) }
    private fun morning() = shown()[AgendaNotify.MORNING]

    /** The one that matters: every reminder of its own still rings, on time and out loud, among all that is new. */
    @Test fun anItemsOwnRemindersAllRingAmongThePingsAndTheSummary() {
        val pay = item("pay", on("22:30", tomorrow.plusDays(1)), 1440, 120).copy(hard = tomorrow.plusDays(2))
        val call = item("call", on("15:00"), 60, 0)
        val lecture = item("lecture", on("09:50", tomorrow.plusDays(1)), 1440, 60, todo = false)
        allOn(pay, call, lecture)
        val loud = HashMap<Long, List<String>>()
        var at = 0L
        ShakyNotifications.after = { tag -> if (tag != AgendaNotify.GROUP && !shown().getValue(tag).silent()) loud[at] = loud[at].orEmpty() + tag }
        while (checkNotNull(armed()).triggerAtMs < on("00:00", tomorrow.plusDays(3))) { at = ring(); runBlocking { Agenda.settle(context, at) } }
        for (item in listOf(pay, call, lecture)) for (before in item.remind)
            assertEquals("${item.id} $before", listOf("agenda:${item.id}"), loud.remove(item.start - before * MIN))
        val next = tomorrow.plusDays(1)
        assertEquals("one sound each time, the reminder's before the summary's", mapOf(on("08:30") to listOf("agenda:pay"), on("08:30", next) to listOf("agenda:pay"),
            on("08:30", next.plusDays(1)) to listOf("agenda:pay"), on("19:00") to listOf("agenda:call")), loud)
    }

    /** The same minute, or the one after: Android gives only the first its full sound, so that must be the reminder. */
    @Test fun aPingNeverTakesTheSoundOfAReminder() = runBlocking {
        val errand = item("errand", on("12:00")); val dinner = item("dinner", on("20:00"), 60, todo = false)
        allOn(errand, dinner)
        settle("19:00")
        assertFalse(shown().getValue("agenda:dinner").silent()); assertTrue(shown().getValue("agenda:errand").silent())

        manager.cancelAll(); cleanPhone(); allOn(errand, item("call", on("23:30"), 60, todo = false))
        Agenda.settle(context, on("18:00")) { it.copy(snoozes = mapOf("call" to AgendaSnooze(on("19:00") + 20_000, on("23:30")))) }
        settle("19:00"); assertTrue(shown().getValue("agenda:errand").silent())
        Agenda.settle(context, on("19:00") + 20_000); assertFalse(shown().getValue("agenda:call").silent())

        // Its post failed: it comes again within the minute.
        manager.cancelAll(); cleanPhone(); allOn(errand, dinner)
        ShakyNotifications.before = { if (it == "agenda:dinner") error("no") }
        settle("19:00"); assertEquals(setOf("agenda:errand"), shown().keys); assertTrue(shown().getValue("agenda:errand").silent())
        ShakyNotifications.before = {}
        settle("19:01"); assertFalse(shown().getValue("agenda:dinner").silent())
    }

    @Test fun theSummaryComesOnceInTheGroupAndGoesAtMidnight() {
        allOn(item("a", on("22:30"), 120))
        assertEquals(on("08:30"), armed()?.triggerAtMs)
        val order = ArrayList<String>(); ShakyNotifications.before = { order += it }
        settle("08:30")
        assertEquals(listOf(AgendaNotify.GROUP, AgendaNotify.MORNING), order)
        val summary = checkNotNull(morning())
        assertFalse(summary.silent()); assertEquals(AgendaNotify.GROUP, summary.group); assertEquals(null, summary.actions)
        assertEquals(on("00:00", tomorrow.plusDays(1)) - on("08:30"), summary.timeoutAfter)
        assertEquals("agenda items alone", emptySet<String>(), AgendaNotify.shown(context).keys)
        assertEquals(on("20:30"), armed()?.triggerAtMs)
        settle("08:45"); assertEquals("not put back, not taken away, not said again", 2, order.size); assertTrue(morning() != null && grouped())
        manager.cancel(AgendaNotify.MORNING, 0); restart()
        settle("09:00"); assertNull(morning()); assertFalse("no header left alone", grouped())
    }

    @Test fun openingTheAppTakesTheSummaryAndLeavesTheReminder() = runBlocking {
        allOn(item("a", on("08:00"), 0), item("b", on("22:30"), 120))
        settle("08:00"); settle("08:30")
        assertEquals(setOf("agenda:a", AgendaNotify.MORNING), shown().keys); assertFalse(checkNotNull(morning()).silent())
        HubAlerts.clearOnOpen(context); Agenda.opened(context, on("08:30"))
        assertEquals(setOf("agenda:a"), shown().keys); assertTrue(grouped())
        settle("08:31"); assertNull(morning())
        // Without a reminder the group goes too.
        Agenda.settle(context, on("08:32")) { it.copy(ringing = emptyMap(), summary = AgendaSummary()) }
        assertTrue(morning() != null)
        Agenda.settle(context, on("08:32")) { it.edited(AgendaEdit("a", AgendaChange.Done, 1, on("08:32"))) }
        assertEquals(setOf(AgendaNotify.MORNING), shown().keys); assertTrue(grouped())
        Agenda.opened(context, on("08:32")); assertTrue(shown().isEmpty()); assertFalse(grouped())
        // The app was opened before the alarm came through: he has seen his day.
        val next = tomorrow.plusDays(1)
        Agenda.settle(context, on("07:00", next)) { it.received(AgendaList(1, false, listOf(item("c", on("22:30", next), 120))), emptySet(), on("07:00", next)) }
        Agenda.opened(context, on("08:30", next))
        Agenda.settle(context, on("08:31", next)); assertNull(morning()); assertFalse(grouped())
    }

    /** By the phone's own clock, which the buttons go by. */
    @Test fun answeringTheLastReminderLeavesTheSummaryInItsGroup() = runBlocking {
        receive(item("a", now, 0))
        AgendaTimes.save(context, AgendaTimes(morning = clockOf(now, zone).withSecond(0).withNano(0), evenings = false))
        Agenda.settle(context, now)
        Agenda.settle(context, now) { it.copy(summary = AgendaSummary()) }
        assertEquals(setOf("agenda:a", AgendaNotify.MORNING), shown().keys)
        ShakyNotifications.late = true; Agenda.done(context, "a"); ShakyNotifications.late = false
        assertEquals(setOf(AgendaNotify.MORNING), shown().keys); assertTrue(grouped())
        Agenda.opened(context, now); assertTrue(shown().isEmpty()); assertFalse(grouped())
    }

    /** Swiped at once, or timed out: Android tells only the receiver. */
    @Test fun theGroupGoesWithASwipedSummaryButNotBeforeAndNeverFromAReminder() {
        allOn(item("a", on("22:30"), 120))
        ShakyNotifications.late = true
        settle("08:30"); settle("08:30")
        ShakyNotifications.late = false; assertTrue("not reported yet", grouped() && morning() != null)
        val gone = shadowOf(checkNotNull(morning()).deleteIntent).savedIntent
        manager.cancel(AgendaNotify.MORNING, 0)
        context.sendBroadcast(gone)
        waitFor { !grouped() }
        // The day after, with a reminder beside it; the old one's word comes late.
        settle("20:30")
        val next = tomorrow.plusDays(1)
        runBlocking { Agenda.settle(context, on("08:30", next)) }
        assertEquals(setOf("agenda:a"), shown().keys - AgendaNotify.MORNING)
        val stands = Agenda.store(context).read().summary.up
        runBlocking { Agenda.morningGone(context, on("08:30"), on("08:32", next)) }
        assertEquals(stands, Agenda.store(context).read().summary.up)
        assertTrue(grouped() && "agenda:a" in shown())
    }

    @Test fun aRestartBringsAPingBackAndNotTheSummary() = runBlocking {
        allOn(item("a", on("22:30", tomorrow.plusDays(1)), 120).copy(hard = tomorrow.plusDays(1)))
        settle("08:30")
        assertEquals(setOf("agenda:a", AgendaNotify.MORNING), shown().keys)
        assertFalse(shown().getValue("agenda:a").silent()); assertTrue("one sound", checkNotNull(morning()).silent())
        manager.cancelAll(); restart()
        Agenda.settle(context, on("08:31"), emptied = true)
        assertEquals(setOf("agenda:a"), shown().keys); assertTrue(shown().getValue("agenda:a").silent())
    }

    @Test fun aSummaryThatCannotBePostedCostsNoReminder() {
        allOn(item("a", on("08:30"), 0), item("b", on("12:00"), 0))
        ShakyNotifications.before = { if (it == AgendaNotify.MORNING) error("no") }
        settle("08:30")
        assertEquals(setOf("agenda:a"), shown().keys); assertFalse(shown().getValue("agenda:a").silent())
        assertEquals("not the recovery a minute from now", on("12:00"), armed()?.triggerAtMs)
        ShakyNotifications.before = { if (it == AgendaNotify.MORNING) throw Died() }
        assertTrue(runCatching { settle("08:40") }.isFailure)
        restart()
        assertEquals(on("08:41"), ring()); settle("08:41")
        assertTrue(morning() != null); assertEquals(on("12:00"), armed()?.triggerAtMs)
    }

    @Test fun aDeathAfterTheSummaryDoesNotSayItTwiceOutLoud() {
        allOn(item("a", on("22:30"), 120))
        ShakyNotifications.after = { if (it == AgendaNotify.MORNING) throw Died() }
        assertTrue(runCatching { settle("08:30") }.isFailure); assertFalse(checkNotNull(morning()).silent())
        restart(); settle("08:31")
        assertTrue(checkNotNull(morning()).silent())
    }

    @Test fun switchedOffTheAgendaSaysNothingInTheMorningEither() {
        allOn(item("a", on("22:30"), 120))
        NotifyPrefs.set(context, NotifyCategory.Agenda, false); settle("08:30")
        NotifyPrefs.set(context, NotifyCategory.Agenda, true); settle("08:31")
        assertTrue(shown().isEmpty()); assertFalse(grouped()); assertEquals(on("20:30"), armed()?.triggerAtMs)
    }

    @Test fun anotherTimeMovesTheAlarmAtOnceAndNeverRingsForThePast() {
        allOn(item("a", on("12:00"), 1440))
        settle("08:30"); manager.cancelAll()
        assertEquals(on("19:00"), armed()?.triggerAtMs)
        AgendaTimes.save(context, AgendaTimes(evening = LocalTime.of(20, 15))); settle("18:00")
        assertEquals(on("20:15"), armed()?.triggerAtMs)
        AgendaTimes.save(context, AgendaTimes(evening = LocalTime.of(17, 0), morning = LocalTime.of(16, 0))); settle("18:01")
        assertTrue(shown().isEmpty()); assertEquals(on("16:00", tomorrow.plusDays(1)), armed()?.triggerAtMs)
        // As Settings does it, against the phone's own clock.
        Agenda.retime(context, AgendaTimes(summary = false, evenings = false))
        // Only the item's own reminder is left, a day before it: still ahead when the test runs before noon.
        val own = on("12:00", LocalDate.now()).takeIf { it > System.currentTimeMillis() }
        waitFor { armed()?.triggerAtMs == own }
    }

    /** The first run after the update: the copy knows no times, and today's evening is past. */
    @Test fun aCopyFromBeforeThePingsLoadsAndRingsForNothingPast() {
        val rent = item("rent", on("12:00"), 0).copy(hard = tomorrow.plusDays(1))
        receive(rent, item("late", on("19:30"), 60), at = on("12:00"))
        assertEquals(setOf("agenda:rent"), shown().keys)
        val file = File(context.filesDir, "agenda.json")
        for (copy in listOf(file, File(file.path + ".bak"))) copy.writeText(org.json.JSONObject(copy.readText()).apply { remove("times"); remove("summary") }.toString())
        restart(); manager.cancel("agenda:rent", 0)
        AgendaTimes.save(context, AgendaTimes())
        settle("20:00")
        assertEquals("its own, an hour and a half late", setOf("agenda:late"), shown().keys)
        assertEquals(on("08:30", tomorrow.plusDays(1)), armed()?.triggerAtMs)
        assertEquals(setOf("rent", "late"), Agenda.store(context).read().ringing.keys)
    }

    // ---------------------------------------------------------------- the screen's taps

    private fun model(server: AgendaServer) = AgendaModel(context, config, server)
    private fun new(title: String, remind: List<Int> = listOf(120)) = AgendaNew(title, true, now + 3 * HOUR, null, null, null, remind, FROM_PHONE + "2026-12-21 17:14:03")
    private fun stored() = Agenda.store(context).read()

    @Test fun anAddWithoutAnAnswerCanBeRepeatedWithoutASecondItem() = runBlocking {
        val server = FakeServer(listOf(item("a", now + HOUR)))
        val model = model(server)
        server.mute = true
        assertTrue(checkNotNull(model.add(new("Pay rent"), false)).maybe)
        server.mute = false
        // Meanwhile the reminder went past, so it would not be asked for any more.
        val again = new("Pay rent", remind = emptyList()).again(new("Pay rent"))
        assertNull(model.add(again, false))
        assertEquals(1, server.items.count { it.title == "Pay rent" })
        assertTrue(stored().items.any { it.title == "Pay rent" })
    }

    @Test fun aChangedAddTakesBackTheTryThatHadArrivedAfterAll() = runBlocking {
        val server = FakeServer(listOf(item("a", now + HOUR)))
        val model = model(server)
        server.mute = true
        model.add(new("Pay ret"), false)
        server.mute = false
        val better = new("Pay rent").again(new("Pay ret"))
        assertNull(model.add(better, true))
        waitFor { server.items.filter { it.open }.map { it.title } == listOf("Item a", "Pay rent") }
    }

    @Test fun anAddedItemShowsAndIsRemindedOfWhenNoListComesAfterIt() = runBlocking {
        val server = FakeServer(emptyList())
        Agenda.add(context, new("Pay rent"), server)
        assertEquals(listOf("Pay rent"), stored().items.map { it.title })
        assertEquals(now + HOUR, armed()?.triggerAtMs)
    }

    @Test fun aTickUndoneAtOnceStaysUndoneEverywhere() = runBlocking {
        val server = FakeServer(listOf(item("a", now + HOUR), item("b", now + HOUR)))
        sync(server)
        val model = model(server)
        repeat(5) { model.tick("a"); model.tick("a") }
        waitFor { server.got.lastOrNull()?.value == 0L && stored().unsent.isEmpty() }
        assertFalse(isDone("a")); assertFalse(isDone("b"))
        assertTrue(server.got.all { it.uid == "a" })
    }

    @Test fun undoingAMovePutsItBackToTheMinute() = runBlocking {
        val server = FakeServer(listOf(item("a", now + HOUR)))
        sync(server)
        val model = model(server)
        model.move(stored().items.single(), now + 48 * HOUR)
        waitFor { server.items.single().start == now + 48 * HOUR }
        checkNotNull(model.bar?.undo)()
        waitFor { server.items.single().start == now + HOUR && stored().items.single().start == now + HOUR }
    }

    @Test fun anItemPutOffToATimeItsRemindersAreTooEarlyForStillRings() = runBlocking {
        receive(item("late", now - 200 * HOUR, 1440, 120), item("none", now - 200 * HOUR), item("far", now - 200 * HOUR, 1440, 120))
        suspend fun moved(id: String, start: Long): Long? { Agenda.edit(context, id, AgendaChange.Move, start); return stored().snoozes[id]?.at }
        val tonight = System.currentTimeMillis() + 90 * MIN
        assertTrue(checkNotNull(moved("late", tonight)) in tonight - 30 * MIN..tonight - 29 * MIN)
        assertEquals("sooner than an hour: at its time", tonight - 60 * MIN, moved("late", tonight - 60 * MIN))
        assertEquals("he wants no reminder", null, moved("none", tonight)); assertEquals("its own still comes", null, moved("far", tonight + 24 * HOUR))
        assertEquals("back to where it was, long late", null, moved("late", now - 200 * HOUR)?.takeIf { stored().snoozes["late"]?.start == now - 200 * HOUR })
    }

    @Test fun puttingAnItemOffDoesNotRingForAMomentAlreadyPast() = runBlocking {
        receive(item("a", now - HOUR, 1440, 120))
        manager.cancelAll()
        Agenda.edit(context, "a", AgendaChange.Move, now + 23 * HOUR)
        assertTrue(shown().isEmpty()); assertEquals(now + 21 * HOUR, armed()?.triggerAtMs)
    }

    // ---------------------------------------------------------------- offers from the mail

    private fun offer(id: Long, start: Long = now + 3 * HOUR) = AgendaOffer(id, "Offer $id", "why", start, null, 15300)
    private fun offering(vararg offers: AgendaOffer) = FakeServer(listOf(item("a", now + 9 * HOUR, 0))).apply { this.offers = offers.toList() }
    private fun cards(model: AgendaModel): List<OfferRow> = runBlocking {
        kotlinx.coroutines.withTimeoutOrNull(300) { model.watch() }
        model.page!!.rows.filterIsInstance<OfferRow>()
    }

    @Test fun anOfferRingsOnlyOnceItIsAddedAndMakesOneItem() = runBlocking {
        // Its "day before" is an hour ago: he has just read it, so that does not ring.
        val server = offering(offer(7, now + 23 * HOUR), offer(8, now + HOUR))
        sync(server)
        assertEquals(now + 9 * HOUR, armed()?.triggerAtMs)
        restart()
        assertEquals("kept over a restart", listOf(7L, 8L), stored().offered.map { it.id })
        val model = model(server)
        model.accept(7); model.accept(7)
        waitFor { model.bar != null && stored().offered.map { it.id } == listOf(8L) }
        receive(*stored().saved.filter { it.id != "a" }.toTypedArray())
        assertEquals(listOf("mail7"), stored().items.map { it.id })
        assertEquals(now + 21 * HOUR, armed()?.triggerAtMs); assertTrue(shown().isEmpty())
    }

    @Test fun anOfferAddedTooLateForItsRemindersStillRings() = runBlocking {
        val server = offering(offer(7, now - 10 * HOUR))
        sync(server)
        Agenda.accept(context, 7, server)
        assertTrue(shown().isEmpty())
        assertTrue(checkNotNull(armed()).triggerAtMs in (now + HOUR)..(now + HOUR + 60_000))
    }

    @Test fun notNeededOnOneThatWasAddedAfterAllIsSaid() = runBlocking {
        val server = offering(offer(7))
        sync(server)
        Agenda.settle(context) { it.declined(7, System.currentTimeMillis() - 1) }
        server.offers = emptyList(); server.refuse = 409
        server.items += item("mail7", now + 3 * HOUR).copy(source = "mail:15300")
        repeat(2) { sync(server) }
        assertEquals(1, stored().refused.size); assertTrue(stored().declined.isEmpty())
    }

    @Test fun anAddWithNoAnswerKeepsTheCardAndCanBeTappedAgain() = runBlocking {
        val server = offering(offer(7))
        sync(server)
        val model = model(server)
        server.down = true
        model.accept(7)
        waitFor { cards(model).single().trouble != null }
        assertEquals(listOf("a"), stored().items.map { it.id })
        server.down = false
        model.accept(7)
        waitFor { stored().items.count { it.id == "mail7" } == 1 && cards(model).isEmpty() }
    }

    @Test fun anAddWhoseAnswerIsLostStillArrivesOnce() = runBlocking {
        val server = offering(offer(7)).apply { mute = true }
        sync(server)
        model(server).accept(7)
        waitFor { stored().items.count { it.id == "mail7" } == 1 && stored().offered.isEmpty() }
    }

    @Test fun anOfferTheServerHasSettledGoesAway() = runBlocking {
        for (code in listOf(404, 409)) {
            val server = offering(offer(7))
            sync(server)
            server.refuse = code; server.offers = emptyList()
            val model = model(server)
            model.accept(7)
            waitFor { stored().offered.isEmpty() && cards(model).isEmpty() }
        }
    }

    @Test fun notNeededIsSentWhenTheUndoIsOverAlsoWithTheTabClosed() = runBlocking {
        val server = offering(offer(7), offer(8))
        sync(server)
        val model = AgendaModel(context, config, server, declineMs = 500)
        model.decline(7)
        checkNotNull(model.bar).undo!!()
        model.decline(8)
        assertTrue(sync(server)); assertTrue("held back for the Undo", server.declined.isEmpty())
        waitFor { server.declined.isNotEmpty() && model.bar == null }
        assertTrue(sync(server))
        assertEquals(listOf(8L), server.declined); assertEquals(listOf(7L), stored().offered.map { it.id })
    }

    @Test fun notNeededOutlivesTheAppAndAServerThatIsAway() = runBlocking {
        val server = offering(offer(7))
        sync(server)
        Agenda.settle(context) { it.declined(7, System.currentTimeMillis() - 1) }
        restart()
        assertTrue(stored().offered.isEmpty())
        server.refuse = 502
        assertTrue("it does not fail the sync", sync(server)); assertTrue(stored().offered.isEmpty())
        server.refuse = null
        assertTrue(sync(server)); assertEquals(listOf(7L), server.declined)
    }

    @Test fun aRefusedTapIsSaidAndARepeatingItemIsNotTouched() = runBlocking {
        val server = FakeServer(listOf(item("a", now + HOUR), item("b", now + HOUR).copy(recurring = true)))
        sync(server)
        val model = model(server)
        model.tick("b"); model.drop(stored().items.last()); model.move(stored().items.last(), now)
        assertTrue(stored().edits.isEmpty())
        server.refuse = 409
        model.tick("a")
        waitFor { stored().refused.isNotEmpty() }
        assertFalse(isDone("a"))
    }
}
