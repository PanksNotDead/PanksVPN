package com.wdtt.plus

import android.Manifest
import android.app.AlarmManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Последние данные о продлении, полученные от сервера при подключении. */
data class RenewalInfo(
    val renewalAt: Long,
    val notifyDays: Int,
    val receivedAt: Long,
)

/**
 * PanksVPN: уведомление о скором продлении подписки.
 *
 * Сервер присылает дату продления и число дней в ответе на подключение
 * (маркер RENEWAL_NOTICE|дата|дни). Приложение сохраняет их и показывает
 * уведомление один раз за указанное число дней до даты — даже если VPN
 * в этот момент выключен (через AlarmManager).
 */
object RenewalNotifier {
    private const val PREFS = "panks_renewal_notice"
    private const val KEY_AT = "renewal_at"
    private const val KEY_DAYS = "notify_days"
    private const val KEY_NOTIFIED_FOR = "notified_for"
    private const val KEY_RECEIVED_AT = "received_at"

    private val stateFlow = MutableStateFlow<RenewalInfo?>(null)
    private var loaded = false

    /** Дата продления для экрана приложения; обновляется при каждом подключении. */
    fun state(context: Context): StateFlow<RenewalInfo?> {
        if (!loaded) {
            loaded = true
            val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            stateFlow.value = readInfo(prefs)
        }
        return stateFlow.asStateFlow()
    }

    private fun readInfo(prefs: android.content.SharedPreferences): RenewalInfo? {
        val at = prefs.getLong(KEY_AT, 0)
        if (at <= 0) return null
        return RenewalInfo(at, prefs.getInt(KEY_DAYS, 0), prefs.getLong(KEY_RECEIVED_AT, 0))
    }
    private const val CHANNEL_ID = "renewal_notice"
    private const val NOTIFICATION_ID = 0x5245_4E57
    private const val DAY_SECONDS = 86_400L

    /** Разбирает строку из Go-клиента. Возвращает (дата, дни) или null. */
    internal fun parseMarker(line: String): Pair<Long, Int>? {
        if (!line.startsWith("RENEWAL_NOTICE|")) return null
        val parts = line.removePrefix("RENEWAL_NOTICE|").split('|')
        if (parts.size != 2) return null
        val at = parts[0].toLongOrNull()?.takeIf { it >= 0 } ?: return null
        val days = parts[1].toIntOrNull()?.takeIf { it in 0..60 } ?: return null
        return at to days
    }

    /** Момент показа уведомления (unix-секунды) или null, если оно выключено. */
    internal fun notifyAtSeconds(renewalAt: Long, days: Int): Long? =
        if (renewalAt <= 0 || days <= 0) null else renewalAt - days * DAY_SECONDS

    /** Пора ли показать уведомление сейчас (окно — до конца дня продления). */
    internal fun isDue(renewalAt: Long, days: Int, nowSeconds: Long): Boolean {
        val notifyAt = notifyAtSeconds(renewalAt, days) ?: return false
        return nowSeconds >= notifyAt && nowSeconds < renewalAt + DAY_SECONDS
    }

    fun update(context: Context, renewalAt: Long, days: Int) {
        val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        prefs.edit()
            .putLong(KEY_AT, renewalAt)
            .putInt(KEY_DAYS, days)
            .putLong(KEY_RECEIVED_AT, System.currentTimeMillis() / 1000)
            .apply()
        loaded = true
        stateFlow.value = readInfo(prefs)
        check(context)
    }

    fun check(context: Context) {
        val appContext = context.applicationContext
        val prefs = appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val renewalAt = prefs.getLong(KEY_AT, 0)
        val days = prefs.getInt(KEY_DAYS, 0)
        val alarmManager = appContext.getSystemService(AlarmManager::class.java) ?: return
        val pending = alarmIntent(appContext)
        val notifyAt = notifyAtSeconds(renewalAt, days)
        if (notifyAt == null) {
            alarmManager.cancel(pending)
            return
        }
        val now = System.currentTimeMillis() / 1000
        when {
            isDue(renewalAt, days, now) -> {
                alarmManager.cancel(pending)
                if (prefs.getLong(KEY_NOTIFIED_FOR, 0) != renewalAt && show(appContext, renewalAt)) {
                    prefs.edit().putLong(KEY_NOTIFIED_FOR, renewalAt).apply()
                }
            }
            now < notifyAt -> alarmManager.set(AlarmManager.RTC_WAKEUP, notifyAt * 1000, pending)
            else -> alarmManager.cancel(pending)
        }
    }

    private fun alarmIntent(context: Context): PendingIntent = PendingIntent.getBroadcast(
        context,
        NOTIFICATION_ID,
        Intent(context, RenewalAlarmReceiver::class.java),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )

    private fun show(context: Context, renewalAt: Long): Boolean {
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            return false
        }
        val manager = context.getSystemService(NotificationManager::class.java) ?: return false
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "Продление подписки", NotificationManager.IMPORTANCE_DEFAULT)
        )
        val date = Instant.ofEpochSecond(renewalAt).atZone(ZoneId.systemDefault()).toLocalDate()
            .format(DateTimeFormatter.ofPattern("dd.MM.yyyy"))
        val daysLeft = ((renewalAt - System.currentTimeMillis() / 1000 + DAY_SECONDS - 1) / DAY_SECONDS)
            .coerceAtLeast(0)
        val text = if (daysLeft > 0) {
            "Продление VPN $date — осталось дней: $daysLeft. Не забудьте продлить подписку."
        } else {
            "Сегодня ($date) день продления VPN. Не забудьте продлить подписку."
        }
        val openApp = context.packageManager.getLaunchIntentForPackage(context.packageName)
            ?.let {
                PendingIntent.getActivity(
                    context, NOTIFICATION_ID, it,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                )
            }
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification_icon)
            .setContentTitle("Скоро продление PanksVPN")
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setAutoCancel(true)
            .apply { openApp?.let(::setContentIntent) }
            .build()
        return runCatching { manager.notify(NOTIFICATION_ID, notification) }.isSuccess
    }
}

class RenewalAlarmReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        RenewalNotifier.check(context)
    }
}
