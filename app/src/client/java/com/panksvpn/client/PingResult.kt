package com.panksvpn.client

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import com.wdtt.plus.R
import com.wdtt.plus.TunnelManager

/** The answer to the ping button in the VPN notification: a quiet notification that goes away by itself. */
object PingResult {
    private const val CHANNEL = "panks_ping"
    private const val ID = 4207

    fun show(context: Context, server: String, ms: Long) {
        val manager = context.getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel(CHANNEL, context.getString(R.string.ping), NotificationManager.IMPORTANCE_LOW))
        val text = when { ms >= 0 -> "$ms мс"; ms == MEASURING -> "ещё измеряется, нажмите через минуту"; else -> "нет ответа" }
        runCatching {
            manager.notify(ID, NotificationCompat.Builder(context, CHANNEL).setSmallIcon(R.drawable.ic_panks_status)
                .setContentTitle(if (server.isBlank()) "Пинг" else "Пинг · $server").setContentText(text)
                .setTimeoutAfter(20_000).setAutoCancel(true).setSilent(true).build())
        }
    }

    /** The button for the WDTT notification; WDTT's delay comes from its last WireGuard handshake. */
    fun wdttAction(context: Context): NotificationCompat.Action = NotificationCompat.Action(0, context.getString(R.string.ping),
        PendingIntent.getBroadcast(context, 5, Intent(context, WdttPingReceiver::class.java), PendingIntent.FLAG_IMMUTABLE))
}

class WdttPingReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        PingResult.show(context, "WDTT", TunnelManager.handshakeRttMs.value ?: MEASURING)
    }
}
