package com.ikohub.mail

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.core.app.NotificationCompat
import com.ikohub.HubConfig
import com.ikohub.HubTab
import com.ikohub.MainActivity
import com.ikohub.OpenTab
import com.ikohub.R
import com.ikohub.attempt
import com.ikohub.notify.HubAlerts
import com.ikohub.notify.NotifyCategory
import com.ikohub.notify.NotifyPrefs
import java.io.IOException
import java.time.Duration
import java.time.Instant
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * A notification for each new email marked important or urgent. hub-api wakes the phone (reason `mail`, `PhoneWake`);
 * the 15-min worker catches what a wake missed. An email notifies once: a raised level or a dismissed notification never
 * brings it back.
 */
internal object MailAlerts {
    const val OPEN_MAIL = "com.ikohub.mail.OPEN_MAIL"
    const val MAIL_ID = "mailId"
    private const val URGENT = "mail_urgent"
    private const val IMPORTANT = "mail_important"
    private const val TAG = "mail:"
    /** The group's own entry, not an email. Cancelling it takes every email with it. */
    private const val GROUP = "mail-group"
    /** Without one Android 16 takes the group away after 3 days, with every email in it, new ones too. */
    private const val STAYS_MS = 365 * 86_400_000L
    private const val POSTED = "posted"
    private const val POSTED_AT = "postedAt"
    /** Android lists a notification only a while after it was posted, at boot a long while. */
    private const val LAG_MS = 60_000L
    private const val KNOWN = "known"
    private const val MAX_KNOWN = 300
    private val delivery = Mutex()

    /** In [openMail]: no email but the list, where the new ones are (a tap on their group). */
    const val LIST = 0L

    /** A notification tap asked for this email, or for the [LIST]; the Mail tab opens it and clears this. */
    val openMail = MutableStateFlow<Long?>(null)

    /** [post]: what to show now. [known]: every email already handled, to remember. */
    data class Plan(val post: List<MailItem>, val known: Set<Long>)

    /** [known] null = the first check on this phone: what is already there is old news. */
    fun plan(items: List<MailItem>, known: Set<Long>?, now: Instant): Plan {
        val strong = items.filter { it.level == "important" || it.level == "urgent" }
        val post = if (known == null) emptyList() else strong.filter { it.id !in known && it.at > now - Duration.ofDays(1) }
        val ids = strong.map(MailItem::id)
        // The page just read is always kept, or an old id dropped here would notify again.
        return Plan(post.sortedBy(MailItem::at), (ids + known.orEmpty().sortedDescending()).distinct().take(MAX_KNOWN).toSet())
    }

    suspend fun poll(context: Context, config: HubConfig) {
        if (!HubAlerts.allowed(context) || !HubAlerts.networkAllowed(context) || config.token.isBlank()) return
        // Not under the lock: [clear] takes it while the app opens.
        val page = MailApi(config).page(MailFilter.Important, "")
        delivery.withLock {
            val store = store(context)
            val known = store.getStringSet(KNOWN, null)?.mapNotNull(String::toLongOrNull)?.toSet()
            val plan = plan(page.items, known, Instant.now())
            // Emails that were swiped away or timed out can leave the group standing.
            if (plan.post.isEmpty()) attempt { dropGroup(context) }
            if (plan.known == known) return
            // Switched off: still remembered, so switching it on later does not bring up old mail.
            if (NotifyCategory.Mail in NotifyPrefs.enabled(context) && plan.post.isNotEmpty()) {
                post(context, plan.post)
            }
            if (!withContext(Dispatchers.IO) { store.edit().putStringSet(KNOWN, plan.known.map(Long::toString).toSet()).commit() })
                throw IOException("Could not save which emails were shown.")
        }
    }

    private fun channels(context: Context): NotificationManager = context.getSystemService(NotificationManager::class.java).apply {
        createNotificationChannels(listOf(
            NotificationChannel(URGENT, "Urgent email", NotificationManager.IMPORTANCE_HIGH),
            NotificationChannel(IMPORTANT, "Important email", NotificationManager.IMPORTANCE_DEFAULT),
        ))
    }

    /** Subject first, then what it says, then the deadline. */
    fun text(mail: MailItem): String =
        listOfNotNull(mail.subject, mail.summary.takeIf(String::isNotBlank), mail.deadline?.let { "Deadline: $it" }).joinToString("\n")

    private fun store(context: Context) = context.getSharedPreferences("mail_alerts", Context.MODE_PRIVATE)

    fun isMail(tag: String?) = tag != null && (tag.startsWith(TAG) || tag == GROUP)

    /**
     * Opening the app clears every email, also one Android does not list: posted a moment ago, or just tapped. Under the
     * lock, so none is posted into a group that is going.
     */
    suspend fun clear(context: Context) = delivery.withLock {
        val manager = context.getSystemService(NotificationManager::class.java)
        val listed = manager.activeNotifications.mapNotNull { it.tag }.filter { it.startsWith(TAG) }
        (listed + fresh(context)).forEach { manager.cancel(it, 0) }
        manager.cancel(GROUP, 0)
        store(context).edit().remove(POSTED).apply()
    }

    private fun dropGroup(context: Context) {
        val manager = context.getSystemService(NotificationManager::class.java)
        val active = manager.activeNotifications.mapNotNull { it.tag }
        if (GROUP in active && left(active, fresh(context)).isEmpty()) manager.cancel(GROUP, 0)
    }

    /** What was posted so lately that Android may not list it yet. */
    private fun fresh(context: Context): Set<String> = store(context).run {
        if (System.currentTimeMillis() - getLong(POSTED_AT, 0) in 0 until LAG_MS) getStringSet(POSTED, null).orEmpty().toSet() else emptySet()
    }

    /** The emails the group would take along: those Android lists ([active]) and those just [posted]. */
    fun left(active: Collection<String>, posted: Set<String>): Set<String> = active.filter { it.startsWith(TAG) }.toSet() + posted

    /** The group comes first: Android 16 silences an email that would stand loose beside another notification of the app. */
    fun post(context: Context, mails: List<MailItem>) {
        channels(context).notify(GROUP, 0, NotificationCompat.Builder(context, URGENT)
            .setSmallIcon(R.drawable.ic_hub_notification).setContentTitle("Email")
            .setGroup(GROUP).setGroupSummary(true).setGroupAlertBehavior(NotificationCompat.GROUP_ALERT_CHILDREN)
            // One left without emails can lose its summary flag to Android's own grouping, and would then ring here.
            .setOnlyAlertOnce(true)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE).setTimeoutAfter(STAYS_MS)
            .setContentIntent(OpenTab.intent(context, HubTab.Mail)).build())
        store(context).edit().putStringSet(POSTED, fresh(context) + mails.map { TAG + it.id }).putLong(POSTED_AT, System.currentTimeMillis()).apply()
        mails.forEach { notify(context, it) }
    }

    private fun notify(context: Context, mail: MailItem) {
        // The data URI keeps each email's PendingIntent its own, so a tap never opens another email.
        val open = Intent(context, MainActivity::class.java).setAction(OPEN_MAIL).setData(Uri.parse("ikohub://mail/${mail.id}"))
            .putExtra(MAIL_ID, mail.id).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        channels(context).notify(TAG + mail.id, 0, NotificationCompat.Builder(context, if (mail.level == "urgent") URGENT else IMPORTANT)
            .setSmallIcon(R.drawable.ic_hub_notification)
            .setContentTitle(mail.sender).setContentText(mail.subject)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text(mail)))
            .setSubText(mail.mailbox.takeIf { it != "Gmail" })
            .setWhen(mail.at.toEpochMilli()).setShowWhen(true)
            .setGroup(GROUP).setOnlyAlertOnce(true).setAutoCancel(true)
            .setCategory(NotificationCompat.CATEGORY_EMAIL)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setContentIntent(PendingIntent.getActivity(context, 0, open, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
            .build())
    }
}
