package com.ikohub.machines

import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import com.ikohub.notify.NotifyCategory
import com.ikohub.notify.NotifyPrefs
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class UpdateAlertsTest {
    private val context: Context = RuntimeEnvironment.getApplication()
    private val manager = context.getSystemService(NotificationManager::class.java)
    private fun notice(id: String) = UpdateNotice(id, "Title $id", "Body $id")
    /** The titles in the shade by tag, without the group's own entries. */
    private fun shade() = manager.activeNotifications.filter { it.notification.flags and Notification.FLAG_GROUP_SUMMARY == 0 }
        .associate { it.tag to it.notification.extras.getString(Notification.EXTRA_TITLE) }
    private fun settle(id: String, notice: UpdateNotice?) = runBlocking { UpdateAlerts.settle(context, id, notice) }

    @Test fun aNoticeShowsOncePerIdAndIsTakenBack() {
        settle(PcId, notice("a")); settle(LaptopId, notice("a"))
        assertEquals(mapOf("updates:pc" to "Title a", "updates:laptop" to "Title a"), shade())
        // Swiped away, it stays away: also for a new start of the app, which only has what was saved.
        manager.cancel("updates:pc", 0)
        settle(PcId, notice("a"))
        assertEquals(setOf("updates:laptop"), shade().keys)
        settle(PcId, notice("b"))
        assertEquals("Title b", shade()["updates:pc"])
        // Back to one that was shown before: "b" is over, "a" is old news.
        settle(PcId, notice("a"))
        assertEquals(setOf("updates:laptop"), shade().keys)
        settle(LaptopId, null)
        assertEquals(0, manager.activeNotifications.size)
        settle(LaptopId, notice("a"))
        assertEquals(0, manager.activeNotifications.size)
    }

    @Test fun aTapOpensThatMachine() {
        settle(PcId, notice("a")); settle(LaptopId, notice("b"))
        manager.activeNotifications.forEach {
            val tap = shadowOf(it.notification.contentIntent).savedIntent
            assertEquals(UpdateAlerts.OPEN_MACHINE, tap.action)
            assertEquals(it.tag.substringAfter(':'), tap.getStringExtra(UpdateAlerts.MACHINE))
        }
        assertEquals(NotificationManager.IMPORTANCE_DEFAULT, manager.getNotificationChannel("updates").importance)
    }

    @Test fun switchedOffItShowsNothingAndRemembers() {
        NotifyPrefs.set(context, NotifyCategory.Updates, false)
        settle(PcId, notice("a"))
        NotifyPrefs.set(context, NotifyCategory.Updates, true)
        settle(PcId, notice("a"))
        assertEquals(0, manager.activeNotifications.size)
    }
}
