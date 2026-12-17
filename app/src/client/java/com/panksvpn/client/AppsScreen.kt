package com.panksvpn.client

import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.graphics.Bitmap
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.graphics.drawable.toBitmap
import com.panksvpn.core.AppMode
import com.panksvpn.core.AppRouting
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal class InstalledApp(val name: String, val label: String, val system: Boolean)

internal fun routingSummary(routing: AppRouting): String = when (routing.mode) {
    AppMode.ALL -> "Через VPN идут все приложения"
    AppMode.ONLY -> if (routing.only.isEmpty()) "Выберите приложения для VPN" else "Только выбранные: ${routing.only.size}"
    AppMode.EXCEPT -> if (routing.except.isEmpty()) "Все приложения, исключений нет" else "Все, кроме выбранных: ${routing.except.size}"
}

private fun loadApps(context: Context): List<InstalledApp> {
    val pm = context.packageManager
    val launchable = pm.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0)
        .mapTo(HashSet()) { it.activityInfo.packageName }
    return pm.getInstalledApplications(0).filter { it.packageName != context.packageName }.map {
        InstalledApp(it.packageName, pm.getApplicationLabel(it).toString(), it.flags and ApplicationInfo.FLAG_SYSTEM != 0 && it.packageName !in launchable)
    }.sortedBy { it.label.lowercase() }
}

@Composable
private fun AppIcon(name: String) {
    val context = LocalContext.current
    val icon by produceState<ImageBitmap?>(null, name) {
        value = withContext(Dispatchers.IO) {
            runCatching { context.packageManager.getApplicationIcon(name).toBitmap(96, 96, Bitmap.Config.ARGB_8888).asImageBitmap() }.getOrNull()
        }
    }
    icon?.let { Image(it, null, Modifier.size(38.dp)) } ?: Spacer(Modifier.size(38.dp))
}

@Composable
internal fun AppsScreen(modifier: Modifier, routing: AppRouting, onChange: (AppRouting) -> Unit) {
    val context = LocalContext.current
    var all by remember { mutableStateOf<List<InstalledApp>?>(null) }
    var search by rememberSaveable { mutableStateOf("") }
    var system by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(Unit) { all = withContext(Dispatchers.IO) { loadApps(context) } }
    // Chosen apps stay on top, but the order is fixed on opening so rows do not jump under the finger.
    val first = remember(routing.mode, all) { routing.selected }
    val shown = remember(all, search, system, first) {
        all.orEmpty().filter { (system || !it.system || it.name in first) && (search.isBlank() || it.label.contains(search.trim(), true) || it.name.contains(search.trim(), true)) }
            .sortedByDescending { it.name in first }
    }
    LazyColumn(modifier.fillMaxSize().imePadding(), contentPadding = PaddingValues(16.dp, 4.dp, 16.dp, 32.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        item {
            Surface(color = MaterialTheme.colorScheme.surface, shape = RoundedCornerShape(22.dp)) {
                Column(Modifier.padding(vertical = 8.dp)) {
                    ModeRow("Все приложения", "Весь трафик телефона идёт через VPN", routing.mode == AppMode.ALL) { onChange(routing.copy(mode = AppMode.ALL)) }
                    ModeRow("Только выбранные", "Остальные работают напрямую", routing.mode == AppMode.ONLY) { onChange(routing.copy(mode = AppMode.ONLY)) }
                    ModeRow("Все, кроме выбранных", "Например, банки и госуслуги напрямую", routing.mode == AppMode.EXCEPT) { onChange(routing.copy(mode = AppMode.EXCEPT)) }
                }
            }
        }
        if (routing.mode != AppMode.ALL) {
            item {
                Column(Modifier.padding(top = 10.dp, bottom = 4.dp)) {
                    SearchField(search) { search = it }
                    Row(Modifier.fillMaxWidth().padding(top = 6.dp).toggleable(system, role = Role.Switch) { system = it }.padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text("Показать системные", Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                        Switch(system, null)
                    }
                }
            }
            if (all == null) item { CircularProgressIndicator(Modifier.padding(24.dp)) }
            items(shown, key = { it.name }) { app ->
                val checked = app.name in routing.selected
                Row(Modifier.fillMaxWidth().toggleable(checked, role = Role.Checkbox) { onChange(routing.toggle(app.name)) }.padding(horizontal = 4.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    AppIcon(app.name)
                    Spacer(Modifier.width(14.dp))
                    Column(Modifier.weight(1f)) {
                        Text(app.label, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(app.name, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    Checkbox(checked, null)
                }
            }
        }
    }
}

/** Owns the text and the cursor together: with a plain string quick typing can swap letters. */
@Composable
private fun SearchField(initial: String, onChange: (String) -> Unit) {
    var field by remember { mutableStateOf(TextFieldValue(initial, TextRange(initial.length))) }
    OutlinedTextField(field, { field = it; onChange(it.text) }, Modifier.fillMaxWidth(), singleLine = true, shape = RoundedCornerShape(18.dp), placeholder = { Text("Поиск приложения") })
}

@Composable
private fun ModeRow(title: String, hint: String, selected: Boolean, onClick: () -> Unit) {
    Row(Modifier.fillMaxWidth().selectable(selected, role = Role.RadioButton, onClick = onClick).padding(horizontal = 14.dp, vertical = 9.dp), verticalAlignment = Alignment.CenterVertically) {
        RadioButton(selected, null)
        Spacer(Modifier.width(12.dp))
        Column { Text(title); Text(hint, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
    }
}
