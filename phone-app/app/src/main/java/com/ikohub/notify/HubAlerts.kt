package com.ikohub.notify

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.ikohub.HubTab
import com.ikohub.JustPosted
import com.ikohub.OpenTab
import com.ikohub.R
import com.ikohub.agenda.Agenda
import com.ikohub.agenda.AgendaNotify
import com.ikohub.attempt
import com.ikohub.hubConfigs
import com.ikohub.localNetwork
import com.ikohub.machines.UpdateAlerts
import com.ikohub.mail.MailAlerts
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChangedBy
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/** What all notifications share: the permission checks, the 15-minute check and the live listener. */
internal object HubAlerts {
    const val LIVE_ID = 1
    const val LIVE = "hub_live"

    fun allowed(context: Context) = NotificationManagerCompat.from(context).areNotificationsEnabled() &&
        (Build.VERSION.SDK_INT < 33 || context.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED)

    fun networkAllowed(context: Context) = Build.VERSION.SDK_INT < 37 ||
        context.checkSelfPermission(localNetwork) == PackageManager.PERMISSION_GRANTED

    private fun prefs(context: Context) = context.getSharedPreferences("hub_alerts", Context.MODE_PRIVATE)

    /** Called while the app is open and signed in; also brings Live alerts back after Android killed them. */
    fun schedule(context: Context) {
        val work = PeriodicWorkRequestBuilder<HubAlertWorker>(15, TimeUnit.MINUTES)
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .build()
        WorkManager.getInstance(context).enqueueUniquePeriodicWork("hub-alerts", ExistingPeriodicWorkPolicy.KEEP, work)
        resumeLive(context)
    }

    fun setLive(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean("live", enabled).apply()
        val intent = Intent(context, LiveAlertsService::class.java)
        if (enabled && allowed(context) && networkAllowed(context)) {
            ContextCompat.startForegroundService(context, intent)
            LiveAlertsService.requested = true
        } else {
            context.stopService(intent)
            LiveAlertsService.requested = false
            if (!enabled) PhoneWake.unregisterLater(context)
        }
    }

    /** The switch shows what the user chose; a killed service is restarted at the next chance. */
    fun running(context: Context) =
        allowed(context) && networkAllowed(context) && prefs(context).getBoolean("live", false)

    /**
     * Restarts Live alerts if the user turned them on but the process was killed (Samsung does this a lot).
     * From the background this only works when the app is exempt from battery optimisation; otherwise
     * Android refuses the start and the next app launch retries.
     */
    fun resumeLive(context: Context) {
        if (running(context) && !LiveAlertsService.requested) attempt {
            ContextCompat.startForegroundService(context, Intent(context, LiveAlertsService::class.java))
            LiveAlertsService.requested = true
        }
    }

    /** Opening the app is seeing its notifications. Reminders are left alone: they stay until they are answered. */
    suspend fun clearOnOpen(context: Context) {
        val manager = context.getSystemService(NotificationManager::class.java)
        manager.activeNotifications
            .filter { it.notification.flags and (Notification.FLAG_ONGOING_EVENT or Notification.FLAG_FOREGROUND_SERVICE) == 0 }
            .filterNot { AgendaNotify.isAgenda(it.tag) || MailAlerts.isMail(it.tag) || UpdateAlerts.isUpdates(it.tag) }
            .onEach { attempt { manager.cancel(it.tag, it.id) } }
            .let { gone -> JustPosted.remove(gone.mapNotNull { it.tag }) }
        attempt { MailAlerts.clear(context) }
    }

    fun liveNotification(context: Context): Notification {
        context.getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(LIVE, "Live alerts running", NotificationManager.IMPORTANCE_MIN).apply {
                description = "Shown while Live alerts wait for the server to wake the phone."
            })
        return NotificationCompat.Builder(context, LIVE).setSmallIcon(R.drawable.ic_hub_notification)
            .setContentTitle("Live alerts").setContentText("Listening for new alerts")
            .setOngoing(true).setContentIntent(OpenTab.intent(context, HubTab.Agenda)).setShowWhen(false)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .build()
    }
}

/** The safety net under Live alerts: every 15 minutes, whatever Android did to the listener. */
class HubAlertWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result = attempt {
        // Before the wait: the reminders on the phone need no network, and Android can stop this run while it waits.
        attempt { Agenda.settle(applicationContext) }
        HubAlerts.resumeLive(applicationContext)
        PhoneWake.awaitNetwork(applicationContext)
        val config = applicationContext.hubConfigs().first()
        // Keeps the server's push registration fresh (it forgets a phone after 24 h of failed wakes).
        if (HubAlerts.running(applicationContext)) attempt { PhoneWake.register(config) }
        // Their own attempts: a failed read of one must not hold back the other.
        val agenda = attempt { Agenda.sync(applicationContext, config) }
        val mail = attempt { MailAlerts.poll(applicationContext, config) }
        // Never a reason to retry: a laptop that is closed is normal.
        attempt { UpdateAlerts.poll(applicationContext, config) }
        agenda.getOrThrow()
        mail.getOrThrow()
    }.fold({ Result.success() }, { Result.retry() })
}

/** Live alerts: keeps [PushListener] open so the server can wake the phone without a push provider. */
class LiveAlertsService : Service() {
    companion object {
        @Volatile internal var requested = false
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var started = false

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!started) {
            startForeground(HubAlerts.LIVE_ID, HubAlerts.liveNotification(this))
            started = true
            requested = true
            scope.launch {
                // Only the server's settings restart the listener (not a switch of the PC's OS).
                hubConfigs().distinctUntilChangedBy { it.hub to it.token }.collectLatest { config ->
                    while (HubAlerts.allowed(this@LiveAlertsService) &&
                        HubAlerts.networkAllowed(this@LiveAlertsService) && config.token.isNotBlank()) {
                        // A server without `/api/phone` can't wake the phone: the 15-min worker covers it meanwhile.
                        when (PushListener(this@LiveAlertsService, config).run()) {
                            PushListener.Outcome.Stopped -> break
                            PushListener.Outcome.Unsupported -> delay(30 * 60_000L)
                        }
                    }
                    stopSelf()
                }
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        requested = false
        scope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
