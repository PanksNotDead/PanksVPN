package com.panksvpn.ui

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import com.wdtt.plus.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** One state for the whole app, so the card, the dialog and the settings button agree. */
object UpdateState {
    sealed interface Status {
        data object Idle : Status
        data object Checking : Status
        data object Latest : Status
        data class Available(val release: Updates.Release) : Status
        data class Failed(val message: String) : Status
    }

    private val state = MutableStateFlow<Status>(Status.Idle)
    val status = state.asStateFlow()
    /** The person pressed "check": the answer comes as a dialog, wherever the screen is scrolled. */
    private val askedFlow = MutableStateFlow(false)
    val asked = askedFlow.asStateFlow()
    private const val PREFS = "panks-updates"
    private const val EVERY = 6 * 3_600_000L

    /** Quietly once in six hours, or right away when the person asks. */
    suspend fun check(context: Context, manual: Boolean) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val now = System.currentTimeMillis()
        if (manual) askedFlow.value = true
        if (!manual && now - prefs.getLong("checked", 0) in 0 until EVERY) return
        if (state.value is Status.Checking) return
        state.value = Status.Checking
        state.value = try {
            val release = withContext(Dispatchers.IO) { Updates.check() }
            prefs.edit().putLong("checked", now).apply()
            when {
                release == null -> if (manual) Status.Latest else Status.Idle
                !manual && prefs.getString("skipped", "") == release.version -> Status.Idle
                else -> Status.Available(release)
            }
        } catch (e: Exception) {
            if (manual) Status.Failed("Не удалось проверить обновления: ${e.message ?: "нет связи с GitHub"}") else Status.Idle
        }
    }

    fun skip(context: Context, release: Updates.Release) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString("skipped", release.version).apply()
        dismiss()
    }

    fun dismiss() { state.value = Status.Idle; askedFlow.value = false }

    fun download(context: Context, release: Updates.Release) {
        runCatching { context.startActivity(Updates.downloadIntent(release)) }
        dismiss()
    }

    /** Background: tells about a new version once, in a notification, even when the app is not opened. */
    internal suspend fun checkQuietly(context: Context) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val release = withContext(Dispatchers.IO) { Updates.check() } ?: return
        if (release.version == prefs.getString("skipped", "") || release.version == prefs.getString("notified", "")) return
        prefs.edit().putString("notified", release.version).apply()
        notify(context, release)
    }

    private fun notify(context: Context, release: Updates.Release) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        manager.createNotificationChannel(NotificationChannel("panks_updates", "Обновления", NotificationManager.IMPORTANCE_DEFAULT))
        if (!NotificationManagerCompat.from(context).areNotificationsEnabled()) return
        val open = context.packageManager.getLaunchIntentForPackage(context.packageName)
        val tap = PendingIntent.getActivity(context, 31, open, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val get = PendingIntent.getActivity(context, 32, Updates.downloadIntent(release), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val text = release.notes.lines().firstOrNull { it.isNotBlank() && !it.startsWith("Версия") }?.replace("**", "")?.removePrefix("- ") ?: "Нажмите, чтобы посмотреть"
        runCatching {
            manager.notify(7300, NotificationCompat.Builder(context, "panks_updates").setSmallIcon(R.drawable.ic_notification_icon)
                .setContentTitle("Доступна версия ${release.version}").setContentText(text)
                .setContentIntent(tap).addAction(0, "Скачать", get).setAutoCancel(true).build())
        }
    }
}

/** Twice a day, with any network: looks for a new version without the app being opened. */
class UpdateJobService : JobService() {
    private var job: Job? = null
    override fun onStartJob(params: JobParameters): Boolean {
        job = CoroutineScope(Dispatchers.IO).launch {
            try { UpdateState.checkQuietly(applicationContext) } catch (_: Exception) { } finally { jobFinished(params, false) }
        }
        return true
    }
    override fun onStopJob(params: JobParameters): Boolean { job?.cancel(); return true }

    companion object {
        private const val ID = 7301
        fun schedule(context: Context) {
            val jobs = context.getSystemService(JobScheduler::class.java) ?: return
            if (jobs.getPendingJob(ID) != null) return
            runCatching {
                jobs.schedule(JobInfo.Builder(ID, ComponentName(context, UpdateJobService::class.java))
                    .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY).setPeriodic(12 * 3_600_000L, 3 * 3_600_000L).setPersisted(true).build())
            }
        }
    }
}

/** A card for a version found by the quiet check; an answer to "check" comes as [UpdateDialog]. */
@Composable
fun UpdateCard(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val s by UpdateState.status.collectAsState()
    val asked by UpdateState.asked.collectAsState()
    LaunchedEffect(Unit) { UpdateState.check(context, manual = false) }
    val status = s
    if (asked || status !is UpdateState.Status.Available) return
    Surface(modifier.fillMaxWidth().testTag("update-card"), color = MaterialTheme.colorScheme.surface, shape = RoundedCornerShape(22.dp)) {
        Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Доступна версия ${status.release.version}", style = MaterialTheme.typography.titleMedium)
            Notes(status.release)
            Button({ UpdateState.download(context, status.release) }, Modifier.fillMaxWidth()) { Text("Скачать") }
            TextButton({ UpdateState.skip(context, status.release) }, Modifier.fillMaxWidth()) { Text("Пропустить эту версию") }
        }
    }
}

/** Put it next to the "check for updates" button: the answer pops up over the screen. */
@Composable
fun UpdateDialog() {
    val context = LocalContext.current
    val s by UpdateState.status.collectAsState()
    val asked by UpdateState.asked.collectAsState()
    val status = s
    if (!asked || status is UpdateState.Status.Idle) return
    AlertDialog(UpdateState::dismiss, modifier = Modifier.testTag("update-dialog"), title = {
        Text(when (status) {
            is UpdateState.Status.Available -> "Доступна версия ${status.release.version}"
            UpdateState.Status.Latest -> "У вас последняя версия"
            is UpdateState.Status.Failed -> "Не получилось"
            else -> "Проверяю обновления…"
        })
    }, text = {
        when (status) {
            is UpdateState.Status.Available -> Column(Modifier.heightIn(max = 360.dp).verticalScroll(rememberScrollState())) {
                Notes(status.release, lines = 30)
                Text("Файл скачает браузер, потом откройте его, чтобы установить.", style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(top = 10.dp))
            }
            is UpdateState.Status.Failed -> Text(status.message)
            UpdateState.Status.Checking -> LinearProgressIndicator(Modifier.fillMaxWidth())
            else -> Unit
        }
    }, confirmButton = {
        if (status is UpdateState.Status.Available) Button({ UpdateState.download(context, status.release) }) { Text("Скачать") }
        else TextButton(UpdateState::dismiss) { Text("Хорошо") }
    }, dismissButton = {
        if (status is UpdateState.Status.Available) TextButton(UpdateState::dismiss) { Text("Позже") }
    })
}

@Composable
private fun Notes(release: Updates.Release, lines: Int = 6) {
    if (release.notes.isNotBlank()) Text(release.notes.lines().filter { it.isNotBlank() }.take(lines).joinToString("\n").replace("**", ""),
        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
}
