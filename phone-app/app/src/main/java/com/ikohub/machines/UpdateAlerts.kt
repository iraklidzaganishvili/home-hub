package com.ikohub.machines

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.core.app.NotificationCompat
import com.ikohub.HubConfig
import com.ikohub.MainActivity
import com.ikohub.PcHost
import com.ikohub.R
import com.ikohub.attempt
import com.ikohub.notify.HubAlerts
import com.ikohub.notify.NotifyCategory
import com.ikohub.notify.NotifyPrefs
import java.io.IOException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * One notification per machine for its system updates. The machine words it and gives it an id (`notice`): each id shows
 * once, and goes again when the machine no longer says it. Asked by the 15-min worker and along with new mail, so there is
 * nothing to do for the server.
 */
internal object UpdateAlerts {
    const val OPEN_MACHINE = "com.ikohub.machines.OPEN_MACHINE"
    const val MACHINE = "machine"
    private const val CHANNEL = "updates"
    private const val TAG = "updates:"
    /** Each notification has its own group: Android 16 silences one that stands loose beside others of the app. */
    private const val GROUP = "updates-group:"
    /** Without one Android 16 takes a group away after 3 days; a batch can wait for weeks. */
    private const val STAYS_MS = 365 * 86_400_000L
    /** Android lists a notification only a while after it was posted. */
    private const val LAG_MS = 60_000L
    private const val MAX_KNOWN = 20
    private val delivery = Mutex()

    /** A tap asked for this machine; the Machines tab opens it and clears this. */
    val openMachine = MutableStateFlow<String?>(null)

    /** [post]: show this now, over the one before. [takeBack]: what is shown no longer holds. [known]: ids shown, newest last. */
    data class Plan(val post: UpdateNotice?, val takeBack: Boolean, val known: List<String>)

    fun plan(notice: UpdateNotice?, known: List<String>): Plan = when {
        notice == null -> Plan(null, true, known)
        notice.id !in known -> Plan(notice, false, (known + notice.id).takeLast(MAX_KNOWN))
        // An older one again: the one shown since then is over.
        else -> Plan(null, notice.id != known.last(), known - notice.id + notice.id)
    }

    fun isUpdates(tag: String?) = tag != null && (tag.startsWith(TAG) || tag.startsWith(GROUP))

    private fun store(context: Context) = context.getSharedPreferences("update_alerts", Context.MODE_PRIVATE)

    fun pollSoon(context: Context, config: HubConfig) {
        val app = context.applicationContext
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch { attempt { poll(app, config) } }
    }

    /** A machine that doesn't answer changes nothing. */
    suspend fun poll(context: Context, config: HubConfig) {
        if (!HubAlerts.allowed(context) || !HubAlerts.networkAllowed(context) || config.token.isBlank()) return
        // The side kept from the app's last run may be the other system, or an agent from before it knew about updates.
        PcHost.check(config)
        val side = PcHost.side.value
        val current = PcHost.apply(config, side)
        val api = UpdatesApi(current)
        coroutineScope {
            updatesBases(current, side).forEach { (id, base) -> launch { attempt { settle(context, id, api.status(base).notice) } } }
        }
    }

    suspend fun settle(context: Context, id: String, notice: UpdateNotice?) = delivery.withLock {
        val store = store(context)
        val known = store.getString("known:$id", null)?.split('\n').orEmpty()
        val plan = plan(notice, known)
        if (plan.takeBack) cancel(context, id) else if (plan.post == null) tidy(context, id)
        if (plan.known == known) return@withLock
        // Switched off: still remembered, so switching it on later does not bring up an old one.
        if (plan.post != null && NotifyCategory.Updates in NotifyPrefs.enabled(context)) post(context, id, plan.post)
        val saved = withContext(Dispatchers.IO) {
            store.edit().putString("known:$id", plan.known.joinToString("\n")).putLong("at:$id", System.currentTimeMillis()).commit()
        }
        if (!saved) throw IOException("Could not save which updates were announced.")
    }

    private fun cancel(context: Context, id: String) = context.getSystemService(NotificationManager::class.java).run {
        cancel(TAG + id, 0)
        cancel(GROUP + id, 0)
    }

    /** Swiped away, it can leave its group standing. */
    private fun tidy(context: Context, id: String) {
        if (System.currentTimeMillis() - store(context).getLong("at:$id", 0) in 0 until LAG_MS) return
        val shown = context.getSystemService(NotificationManager::class.java).activeNotifications.mapNotNull { it.tag }
        if (GROUP + id in shown && TAG + id !in shown) cancel(context, id)
    }

    /** Tapped: it did its work, and the machine opens. */
    fun opened(context: Context, id: String) {
        cancel(context, id)
        openMachine.value = id
    }

    /** The app itself saw that it no longer holds. */
    suspend fun takeBack(context: Context, id: String) = delivery.withLock { cancel(context, id) }

    private fun post(context: Context, id: String, notice: UpdateNotice) {
        val manager = context.getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel(CHANNEL, "Updates", NotificationManager.IMPORTANCE_DEFAULT))
        // The data URI keeps each machine's PendingIntent its own.
        val open = PendingIntent.getActivity(context, 0, Intent(context, MainActivity::class.java).setAction(OPEN_MACHINE)
            .setData(Uri.parse("ikohub://machine/$id")).putExtra(MACHINE, id)
            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        fun base() = NotificationCompat.Builder(context, CHANNEL).setSmallIcon(R.drawable.ic_hub_notification)
            .setContentTitle(notice.title).setGroup(GROUP + id).setGroupAlertBehavior(NotificationCompat.GROUP_ALERT_CHILDREN)
            .setContentIntent(open).setTimeoutAfter(STAYS_MS)
        manager.notify(GROUP + id, 0, base().setGroupSummary(true).setOnlyAlertOnce(true).build())
        manager.notify(TAG + id, 0, base().setContentText(notice.body).setStyle(NotificationCompat.BigTextStyle().bigText(notice.body))
            .setAutoCancel(true).build())
    }
}
