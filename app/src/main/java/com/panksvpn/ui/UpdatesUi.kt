package com.panksvpn.ui

import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** One state for the whole app, so the card and the settings button agree. */
object UpdateState {
    sealed interface Status {
        data object Idle : Status
        data object Checking : Status
        data object Latest : Status
        data class Available(val release: Updates.Release) : Status
        data class Downloading(val release: Updates.Release, val percent: Int) : Status
        data class Failed(val message: String) : Status
    }

    private val state = MutableStateFlow<Status>(Status.Idle)
    val status = state.asStateFlow()
    private const val PREFS = "panks-updates"
    private const val EVERY = 6 * 3_600_000L

    /** Quietly once in six hours, or right away when the person asks. */
    suspend fun check(context: Context, manual: Boolean) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val now = System.currentTimeMillis()
        if (!manual && now - prefs.getLong("checked", 0) in 0 until EVERY) return
        if (state.value is Status.Checking || state.value is Status.Downloading) return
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
        state.value = Status.Idle
    }

    fun dismiss() { state.value = Status.Idle }

    suspend fun install(context: Context, release: Updates.Release) {
        if (!Updates.canInstall(context)) {
            context.startActivity(Updates.permissionIntent(context).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
            state.value = Status.Failed("Разрешите установку из этого приложения и нажмите «Обновить» ещё раз")
            return
        }
        state.value = Status.Downloading(release, 0)
        try {
            val file = withContext(Dispatchers.IO) { Updates.download(context, release) { p -> state.value = Status.Downloading(release, p) } }
            state.value = Status.Available(release)
            Updates.install(context, file)
        } catch (e: Exception) {
            state.value = Status.Failed(e.message ?: "Не получилось скачать обновление")
        }
    }
}

/** Shows itself only when there is something to say about updates. */
@Composable
fun UpdateCard(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var status by remember { mutableStateOf<UpdateState.Status>(UpdateState.Status.Idle) }
    LaunchedEffect(Unit) { UpdateState.status.collect { status = it } }
    LaunchedEffect(Unit) { UpdateState.check(context, manual = false) }
    val s = status
    if (s is UpdateState.Status.Idle || s is UpdateState.Status.Checking) return
    Surface(modifier.fillMaxWidth().testTag("update-card"), color = MaterialTheme.colorScheme.surface, shape = RoundedCornerShape(22.dp)) {
        Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            when (s) {
                is UpdateState.Status.Available -> {
                    Text("Доступна версия ${s.release.version}", style = MaterialTheme.typography.titleMedium)
                    if (s.release.notes.isNotBlank()) Text(s.release.notes.lines().filter { it.isNotBlank() }.take(6).joinToString("\n").replace("**", ""),
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Button({ scope.launch { UpdateState.install(context, s.release) } }, Modifier.fillMaxWidth()) { Text("Обновить") }
                    TextButton({ UpdateState.skip(context, s.release) }, Modifier.fillMaxWidth()) { Text("Пропустить эту версию") }
                }
                is UpdateState.Status.Downloading -> {
                    Text("Скачиваю версию ${s.release.version}…", style = MaterialTheme.typography.titleMedium)
                    LinearProgressIndicator({ s.percent / 100f }, Modifier.fillMaxWidth())
                }
                is UpdateState.Status.Latest -> {
                    Text("У вас последняя версия", style = MaterialTheme.typography.titleMedium)
                    TextButton(UpdateState::dismiss) { Text("Хорошо") }
                }
                is UpdateState.Status.Failed -> {
                    Text(s.message, color = MaterialTheme.colorScheme.error)
                    TextButton(UpdateState::dismiss) { Text("Закрыть") }
                }
                else -> Unit
            }
        }
    }
}
