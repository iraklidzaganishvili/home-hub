package com.ikohub.mail

import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import com.ikohub.MainActivity
import java.time.Instant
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
class MailNotificationTest {
    private val context: Context = RuntimeEnvironment.getApplication()
    private fun mail(id: Long, level: String) =
        MailItem(id, Instant.parse("2026-12-18T20:00:00Z"), "School", "Housing", "Deposit $id", level, "Pay it.", null, emptyList())

    @Test fun eachEmailGetsItsOwnNotificationThatOpensIt() {
        MailAlerts.post(context, listOf(mail(7, "urgent"), mail(8, "important")))
        val manager = context.getSystemService(NotificationManager::class.java)
        val (groups, emails) = manager.activeNotifications.partition { it.notification.flags and Notification.FLAG_GROUP_SUMMARY != 0 }
        val shown = emails.associateBy { it.tag }
        assertEquals(setOf("mail:7", "mail:8"), shown.keys)
        // Loose, or in a group that sounds for them, they would come in silently.
        assertEquals(setOf(groups.single().notification.group), emails.map { it.notification.group }.toSet())
        assertEquals(Notification.GROUP_ALERT_CHILDREN, groups.single().notification.groupAlertBehavior)
        for (id in listOf(7L, 8L)) {
            val notification = shown.getValue("mail:$id").notification
            assertEquals("Housing", notification.extras.getString(Notification.EXTRA_TITLE))
            assertEquals("Deposit $id", notification.extras.getCharSequence(Notification.EXTRA_TEXT).toString())
            val tap = shadowOf(notification.contentIntent).savedIntent
            assertEquals(MainActivity::class.java.name, tap.component?.className)
            assertEquals(MailAlerts.OPEN_MAIL, tap.action); assertEquals(id, tap.getLongExtra(MailAlerts.MAIL_ID, 0))
        }
        val loud = { id: Long -> manager.getNotificationChannel(shown.getValue("mail:$id").notification.channelId).importance }
        assertEquals(NotificationManager.IMPORTANCE_HIGH, loud(7)); assertEquals(NotificationManager.IMPORTANCE_DEFAULT, loud(8))
    }

    @Test fun openingTheAppClearsTheEmailsAndTheirGroup() = runBlocking {
        val manager = context.getSystemService(NotificationManager::class.java)
        MailAlerts.post(context, listOf(mail(7, "urgent"), mail(8, "important")))
        // A tap takes its own email away, and leaves the group to the app.
        manager.cancel("mail:7", 0)
        MailAlerts.clear(context)
        assertEquals(0, manager.activeNotifications.size)
    }

    @Test fun theGroupStaysWhileAnEmailIsUnderIt() {
        val active = listOf("mail-group", "mail:7", "agenda:a")
        assertEquals(setOf("mail:7"), MailAlerts.left(active, emptySet()))
        // Just posted, but not listed yet.
        assertEquals(setOf("mail:7", "mail:8"), MailAlerts.left(active, setOf("mail:8")))
        assertEquals(emptySet<String>(), MailAlerts.left(active - "mail:7", emptySet()))
    }
}
