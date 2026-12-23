package com.ikohub.agenda

import android.app.AlarmManager
import android.app.Application
import android.app.NotificationManager
import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.util.SizeF
import android.view.View
import android.view.ViewGroup
import android.widget.CompoundButton
import android.widget.FrameLayout
import android.widget.RemoteViews
import android.widget.TextView
import com.ikohub.R
import java.lang.reflect.Proxy
import java.time.LocalDateTime
import java.time.ZoneId
import kotlinx.coroutines.runBlocking
import org.junit.After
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
import org.robolectric.shadows.ShadowAppWidgetManager

/** The phone's widget service with one widget placed, which can also break. */
@Implements(AppWidgetManager::class)
class OneWidget : ShadowAppWidgetManager() {
    companion object {
        var placed = true
        var broken: (() -> Nothing)? = null
        var drawn: RemoteViews? = null
    }
    @Implementation override fun getAppWidgetIds(provider: ComponentName): IntArray { broken?.invoke(); return if (placed) intArrayOf(7) else IntArray(0) }
    @Implementation override fun getAppWidgetOptions(id: Int) =
        Bundle().apply { putParcelableArrayList(AppWidgetManager.OPTION_APPWIDGET_SIZES, arrayListOf(SizeF(336f, 400f), SizeF(700f, 200f))) }
    @Implementation override fun updateAppWidget(id: Int, views: RemoteViews) { drawn = views }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, shadows = [OneWidget::class])
class AgendaWidgetTest {
    private val context: Application = RuntimeEnvironment.getApplication()
    private val noon = LocalDateTime.of(2027, 1, 14, 12, 0).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
    private val tapped = ArrayList<Intent>()

    private fun alarms(type: Int) = shadowOf(context.getSystemService(AlarmManager::class.java)).scheduledAlarms
        .filter { it.type == type }.map { it.triggerAtMs }.sorted()
    private fun receive(vararg items: AgendaItem, at: Long = noon) = runBlocking {
        Agenda.settle(context, at) { it.received(AgendaList(at, false, items.toList()), emptySet(), at) }
    }

    /** The rows as the launcher shows them, by title. A tap lands in [tapped] and goes nowhere: Done would reach the real server. */
    private fun rows(): Map<String, View> {
        val handler = Class.forName("android.widget.RemoteViews\$InteractionHandler")
        val catch = Proxy.newProxyInstance(handler.classLoader, arrayOf(handler)) { _, _, args ->
            tapped += shadowOf(args[1] as PendingIntent).savedIntent; true }
        val root = RemoteViews::class.java.getMethod("apply", Context::class.java, ViewGroup::class.java, handler)
            .invoke(checkNotNull(OneWidget.drawn), context, FrameLayout(context), catch) as View
        val list = root.findViewById<ViewGroup>(R.id.agenda_rows)
        return (0 until list.childCount).map(list::getChildAt).associateBy {
            (it.findViewById<TextView>(R.id.agenda_title) ?: it as TextView).text.toString() } + ("+" to root.findViewById(R.id.agenda_add))
    }
    private fun View.ring() = findViewById<CompoundButton>(R.id.agenda_ring).takeIf { it.visibility == View.VISIBLE }

    @Before fun cleanPhone() {
        Agenda::class.java.getDeclaredField("held").apply { isAccessible = true }.set(null, null)
        shadowOf(context).grantPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
        OneWidget.placed = true; OneWidget.broken = null; OneWidget.drawn = null
    }
    @After fun mend() { OneWidget.broken = null }

    @Test fun aTapActsOnTheRowItLandsOn() {
        receive(item("a", noon + HOUR), item("b/ü 1", noon + 2 * HOUR), item("r", noon + 3 * HOUR).copy(recurring = true),
            item("e", noon + HOUR, todo = false))
        val rows = rows()
        checkNotNull(rows.getValue("Item b/ü 1").ring()).performClick()
        checkNotNull(rows.getValue("Item a").ring()).performClick()
        assertEquals(listOf("b/ü 1", "a"), tapped.map { it.getStringExtra(AgendaNotify.ID) })
        assertTrue(tapped.all { it.action == AgendaReceiver.DONE && it.component?.className == AgendaReceiver::class.java.name })
        assertNull("the server refuses it", rows.getValue("Item r").ring()); assertNull(rows.getValue("Item e").ring())
        tapped.clear()
        rows.filterKeys { it != "+" }.values.forEach(View::performClick)
        assertEquals(listOf("a", "b/ü 1", "r", "e"), tapped.map { it.getStringExtra(AgendaNotify.ID) })
        assertTrue(tapped.all { it.action == AgendaNotify.OPEN && !it.hasExtra(AgendaNotify.ADD) })
        rows.getValue("+").performClick()
        assertTrue(tapped.last().getBooleanExtra("agenda_add", false)); assertFalse(tapped.last().hasExtra(AgendaNotify.ID))
    }

    /** The rows below must not move under a finger that is about to tick the next one. */
    @Test fun aTickedRowKeepsItsPlaceForAMomentThenLeaves() = runBlocking {
        receive(item("a", noon + HOUR), item("b", noon + 2 * HOUR))
        Agenda.settle(context, noon + 1000) { it.edited(AgendaEdit("a", AgendaChange.Done, 1, noon + 1000)) }
        assertEquals(listOf("Item a", "Item b", "+"), rows().keys.toList())
        assertEquals(listOf(true, false), listOf("Item a", "Item b").map { checkNotNull(rows().getValue(it).ring()).isChecked })
        assertEquals("the row leaves by itself", listOf(noon + 11_000), alarms(AlarmManager.RTC))
        AgendaWidget.refresh(context, noon + 11_000)
        assertEquals(listOf("Item b", "+"), rows().keys.toList())
    }

    @Test fun timeAloneChangesItWithoutWakingThePhoneOrTouchingAReminder() = runBlocking {
        receive(item("e", noon - HOUR, todo = false).copy(end = noon + HOUR), item("late", noon + 5 * HOUR, 60))
        assertEquals(listOf(noon + HOUR), alarms(AlarmManager.RTC))
        val reminders = alarms(AlarmManager.RTC_WAKEUP)
        assertTrue(noon + 4 * HOUR in reminders)
        AgendaWidget.refresh(context, noon + HOUR)
        assertEquals("the event is over", listOf("Item late", "+"), rows().keys.toList())
        assertEquals(listOf(noon + 5 * HOUR), alarms(AlarmManager.RTC))
        AgendaWidget.refresh(context, noon + 6 * HOUR)
        assertEquals("then midnight", listOf(noon + 12 * HOUR), alarms(AlarmManager.RTC))
        assertEquals(reminders, alarms(AlarmManager.RTC_WAKEUP))
    }

    @Test fun aBrokenWidgetCostsNoReminder() {
        receive()
        listOf<() -> Nothing>({ throw IllegalStateException("widget") }, { throw NoSuchMethodError("widget") }).forEachIndexed { i, break_ ->
            OneWidget.broken = break_
            receive(item("a$i", noon, 0), item("b$i", noon + HOUR, 0))
            assertEquals(listOf("agenda:a$i"), context.getSystemService(NotificationManager::class.java).activeNotifications.map { it.tag } - AgendaNotify.GROUP)
            assertTrue(noon + HOUR in alarms(AlarmManager.RTC_WAKEUP))
            assertEquals(listOf("a$i", "b$i"), Agenda.store(context).read().items.map(AgendaItem::id))
        }
    }

    @Test fun aLateHeapStillShowsTheNextEventAndACopyThatNeverSyncedSaysSo() {
        receive(*(1..20).map { item("$it", noon - it * HOUR) }.toTypedArray(), item("class", noon + HOUR, todo = false))
        val titles = rows().keys.toList()
        assertEquals(listOf("Item class", "+${21 - (titles.size - 2)} more", "+"), titles.takeLast(3))
        runBlocking { Agenda.settle(context, noon) { AgendaState.LOST } }
        assertEquals(listOf("Open the app to load your agenda", "+"), rows().keys.toList())
    }
}
