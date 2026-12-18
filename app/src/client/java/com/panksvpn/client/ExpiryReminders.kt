package com.panksvpn.client

import android.app.AlarmManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import com.panksvpn.core.ClientState
import com.panksvpn.core.Reminders
import com.wdtt.plus.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/** Status bar warnings before a subscription ends. One alarm is kept: the nearest one. */
object ExpiryReminders {
    private const val CHANNEL = "panks_expiry"
    private const val PREFS = "panks-reminders"

    fun schedule(context: Context, state: ClientState) {
        val app = context.applicationContext
        val prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val shown = prefs.getStringSet("shown", emptySet()).orEmpty()
        val now = System.currentTimeMillis()
        val due = Reminders.due(state.subscriptions, now, shown)
        due.forEach { show(app, it) }
        val live = state.subscriptions.filter { it.expiresAt > now }.map { it.id + ":" + it.expiresAt + ":" }
        // Forget keys of finished or renewed subscriptions so the set does not grow forever.
        val kept = (shown + due.flatMap(Reminders::covered)).filter { key -> live.any { key.startsWith(it) } }.toSet()
        prefs.edit().putStringSet("shown", kept).apply()

        val alarms = app.getSystemService(AlarmManager::class.java)
        val pending = PendingIntent.getBroadcast(app, 0, Intent(app, ExpiryReceiver::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val next = Reminders.next(state.subscriptions, now)
        // Inexact on purpose: no special permission, and a few minutes late is fine.
        if (next == null) alarms.cancel(pending) else alarms.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, next + 30_000, pending)
    }

    private fun show(context: Context, reminder: Reminders.Reminder) {
        val manager = context.getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel(CHANNEL, context.getString(R.string.channel_expiry), NotificationManager.IMPORTANCE_DEFAULT))
        val open = PendingIntent.getActivity(context, 0, Intent(context, ClientActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val text = Reminders.text(reminder)
        val notification = NotificationCompat.Builder(context, CHANNEL).setSmallIcon(R.drawable.ic_panks_status)
            .setContentTitle(context.getString(R.string.expiry_title)).setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text)).setContentIntent(open).setAutoCancel(true).build()
        if (NotificationManagerCompat.from(context).areNotificationsEnabled())
            runCatching { manager.notify(reminder.subscriptionId.hashCode(), notification) }
    }
}

/** Wakes up for the next reminder and after a reboot, when alarms are lost. */
class ExpiryReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val pending = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                val repo = ClientRepository.get(context)
                repo.load()
                ExpiryReminders.schedule(context, repo.state.value)
            } catch (_: Exception) {
            } finally { pending.finish() }
        }
    }
}
