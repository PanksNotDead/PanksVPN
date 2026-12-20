package com.panksvpn.admin

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import com.panksvpn.admin.core.Server
import com.wdtt.plus.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** Settings of the admin app that are not about servers. */
object AdminPrefs {
    private const val NAME = "panks-admin-prefs"
    private fun prefs(context: Context) = context.applicationContext.getSharedPreferences(NAME, Context.MODE_PRIVATE)
    fun alerts(context: Context) = prefs(context).getBoolean("alerts", true)
    fun setAlerts(context: Context, on: Boolean) { prefs(context).edit().putBoolean("alerts", on).apply(); Alerts.schedule(context) }
    fun lock(context: Context) = prefs(context).getBoolean("lock", false)
    fun setLock(context: Context, on: Boolean) = prefs(context).edit().putBoolean("lock", on).apply()
    internal fun problems(context: Context): Set<String> = prefs(context).getStringSet("problems", emptySet()).orEmpty()
    internal fun setProblems(context: Context, set: Set<String>) = prefs(context).edit().putStringSet("problems", set).apply()
}

/**
 * Every half hour in the background: is every server alive, are VLESS and WDTT running, is there room on the disk.
 * A problem is announced once when it appears and once when it is gone.
 */
object Alerts {
    private const val CHANNEL = "panks_alerts"
    private const val JOB = 91
    const val DISK_FULL = 90

    /** Problems of one server as stable keys (for remembering) with their text. */
    fun problems(server: Server, live: Live?): Map<String, String> {
        val status = live?.status
        if (status == null) return mapOf("${server.id}:down" to "не отвечает" + live?.error?.takeIf { it.isNotBlank() }?.let { ": $it" }.orEmpty())
        return buildMap {
            if (!status.xrayRunning) put("${server.id}:xray", "VLESS (Xray) остановлен")
            if (status.wdttInstalled && !status.wdttRunning) put("${server.id}:wdtt", "WDTT остановлен")
            if (status.disk >= DISK_FULL) put("${server.id}:disk", "диск заполнен на ${status.disk}%")
        }
    }

    fun schedule(context: Context) {
        val app = context.applicationContext
        val jobs = app.getSystemService(JobScheduler::class.java) ?: return
        if (!AdminPrefs.alerts(app)) { jobs.cancel(JOB); return }
        if (jobs.getPendingJob(JOB) != null) return
        jobs.schedule(JobInfo.Builder(JOB, ComponentName(app, AlertJobService::class.java))
            .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY).setPeriodic(30 * 60_000L, 10 * 60_000L).setPersisted(true).build())
    }

    suspend fun check(context: Context) {
        val app = context.applicationContext
        if (!online(app)) return // Without internet every server would look dead.
        val repo = AdminRepository.get(app)
        repo.refresh()
        val servers = repo.state.value.servers.filter { it.pendingCert.isEmpty() }
        val now = servers.flatMap { s -> problems(s, repo.live.value[s.id]).map { (k, v) -> Triple(k, s, v) } }
        val before = AdminPrefs.problems(app)
        // A server that does not answer may be a short hiccup: it is announced when the next check agrees.
        val waiting = now.filter { it.first.endsWith(":down") && it.first !in before && "?${it.first}" !in before }
        val fresh = now.filter { it !in waiting && it.first !in before }
        val gone = before.filter { k -> !k.startsWith("?") && now.none { it.first == k } }
        AdminPrefs.setProblems(app, (now - waiting.toSet()).mapTo(HashSet()) { it.first } + waiting.map { "?${it.first}" })
        fresh.groupBy { it.second }.forEach { (server, list) -> notify(app, server.id.hashCode(), "Проблема: ${server.name}", list.joinToString("; ") { it.third }) }
        gone.map { it.substringBefore(':') }.distinct().forEach { id ->
            val server = servers.firstOrNull { it.id == id } ?: return@forEach
            if (now.none { it.second.id == id }) notify(app, id.hashCode(), "${server.name} снова работает", "Все проблемы сервера исчезли")
        }
    }

    private fun online(context: Context): Boolean {
        val cm = context.getSystemService(android.net.ConnectivityManager::class.java) ?: return true
        val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return false
        return caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_VALIDATED)
    }

    private fun notify(context: Context, id: Int, title: String, text: String) {
        val manager = context.getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel(CHANNEL, "Проблемы серверов", NotificationManager.IMPORTANCE_HIGH))
        if (!NotificationManagerCompat.from(context).areNotificationsEnabled()) return
        val open = PendingIntent.getActivity(context, 1, Intent(context, AdminActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), PendingIntent.FLAG_IMMUTABLE)
        runCatching {
            manager.notify(7000 + (id and 0xfff), NotificationCompat.Builder(context, CHANNEL).setSmallIcon(R.drawable.ic_notification_icon)
                .setContentTitle(title).setContentText(text).setStyle(NotificationCompat.BigTextStyle().bigText(text))
                .setContentIntent(open).setAutoCancel(true).build())
        }
    }
}

class AlertJobService : JobService() {
    private var job: Job? = null
    override fun onStartJob(params: JobParameters): Boolean {
        job = CoroutineScope(Dispatchers.IO).launch {
            try { Alerts.check(this@AlertJobService) } catch (_: Exception) { } finally { jobFinished(params, false) }
        }
        return true
    }
    override fun onStopJob(params: JobParameters): Boolean { job?.cancel(); return true }
}
