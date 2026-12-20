package com.panksvpn.admin

import android.app.AlarmManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import kotlinx.coroutines.launch
import com.panksvpn.admin.core.AdminState
import com.panksvpn.ui.Deadlines
import com.wdtt.plus.R

/** Reminders to pay for the servers themselves: 3 days, 1 day and 12 hours before the paid date. */
object PaymentReminders {
    private const val CHANNEL = "panks_payment"
    private const val PREFS = "panks-payment"

    fun items(state: AdminState) = state.servers.filter { it.paidUntil > 0 }.map { Deadlines.Item(it.id, it.name, it.paidUntil) }

    fun schedule(context: Context, state: AdminState) {
        val app = context.applicationContext
        val prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val shown = prefs.getStringSet("shown", emptySet()).orEmpty()
        val now = System.currentTimeMillis()
        val items = items(state)
        val due = Deadlines.due(items, now, shown)
        due.forEach { show(app, it) }
        val live = items.map { "${it.id}:${it.at}:" }
        prefs.edit().putStringSet("shown", (shown + due.flatMap(Deadlines::covered)).filter { k -> live.any { k.startsWith(it) } }.toSet()).apply()
        val pending = PendingIntent.getBroadcast(app, 0, Intent(app, PaymentReceiver::class.java), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val alarms = app.getSystemService(AlarmManager::class.java)
        val next = Deadlines.next(items, now)
        if (next == null) alarms.cancel(pending) else alarms.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, next + 30_000, pending)
    }

    private fun show(context: Context, w: Deadlines.Warning) {
        val manager = context.getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel(CHANNEL, "Оплата серверов", NotificationManager.IMPORTANCE_DEFAULT))
        val open = PendingIntent.getActivity(context, 0, Intent(context, AdminActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), PendingIntent.FLAG_IMMUTABLE)
        val text = "Сервер «${w.item.title}» оплачен ещё на ${Deadlines.left(w.lead)}. Продлите аренду у хостера."
        if (NotificationManagerCompat.from(context).areNotificationsEnabled()) runCatching {
            manager.notify(w.item.id.hashCode(), NotificationCompat.Builder(context, CHANNEL).setSmallIcon(R.drawable.ic_notification_icon)
                .setContentTitle("Скоро оплата сервера").setContentText(text).setStyle(NotificationCompat.BigTextStyle().bigText(text))
                .setContentIntent(open).setAutoCancel(true).build())
        }
    }
}

/** Wakes up for the next reminder and after a reboot. */
class PaymentReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val pending = goAsync()
        kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO).launch {
            try {
                val repo = AdminRepository.get(context)
                repo.load()
                PaymentReminders.schedule(context, repo.state.value)
            } catch (_: Exception) {
            } finally { pending.finish() }
        }
    }
}
